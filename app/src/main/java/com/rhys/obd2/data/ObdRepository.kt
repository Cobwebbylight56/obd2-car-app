package com.rhys.obd2.data

import android.content.Context
import android.util.Log
import com.rhys.obd2.elm.Elm327
import com.rhys.obd2.elm.ObdError
import com.rhys.obd2.elm.ObdParser
import com.rhys.obd2.obd.Dtc
import com.rhys.obd2.obd.DtcStatus
import com.rhys.obd2.obd.Mode06
import com.rhys.obd2.obd.Mode09
import com.rhys.obd2.obd.MonitorTest
import com.rhys.obd2.obd.Pid
import com.rhys.obd2.obd.PidRegistry
import com.rhys.obd2.obd.Readiness
import com.rhys.obd2.obd.Reading
import com.rhys.obd2.obd.VehicleInfo
import com.rhys.obd2.transport.AdapterDevice
import com.rhys.obd2.transport.AdapterKind
import com.rhys.obd2.transport.BleTransport
import com.rhys.obd2.transport.ClassicBtTransport
import com.rhys.obd2.transport.DemoTransport
import com.rhys.obd2.transport.ObdConnectionException
import com.rhys.obd2.transport.ObdTransport
import com.rhys.obd2.transport.WifiTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether readings are actually arriving, tracked separately from the connection.
 *
 * An open socket is not the same as a working link, and conflating them is what let the
 * dashboard sit frozen: Bluetooth holds a connection to an adapter that has stopped
 * answering, so every read times out while the connection still reports itself as up.
 */
sealed interface LinkState {
    data object Idle : LinkState

    /** Data is arriving. */
    data object Live : LinkState

    /** Nothing has come back for a while. Not yet given up on. */
    data class Stalled(val since: Long, val lastReadingAt: Long) : LinkState

    /** Actively trying to get it back. */
    data class Recovering(val attempt: Int, val step: String) : LinkState

    /** The car isn't there. The app will look again shortly without being asked. */
    data class Waiting(val nextTryAt: Long) : LinkState

    /** Recovery failed and the app has stopped trying by itself. */
    data class Lost(val reason: String, val at: Long = System.currentTimeMillis()) : LinkState
}

/**
 * The warning lights and fault counters the ECU is reporting, as a snapshot to compare.
 *
 * The engine management light is not something the app has to be asked to look for — it is
 * a bit in service 01 PID 01, alongside the number of stored faults, and reading it costs
 * one request. Polling it is the difference between noticing a light came on while the app
 * was running and only finding out when somebody presses "read codes".
 */
data class WarningState(
    val milOn: Boolean,
    val storedCount: Int,
    val at: Long = System.currentTimeMillis(),
)

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val step: String) : ConnectionState
    data class Connected(
        val deviceName: String,
        val kind: AdapterKind,
        val adapter: String?,
        val protocol: String?,
    ) : ConnectionState
    data class Failed(val message: String, val deviceName: String?) : ConnectionState
}

/** One PID's current value plus enough history to draw a sparkline. */
data class LiveValue(
    val pid: Int,
    val readings: List<Reading>,
    val timestamp: Long,
    val history: List<Float> = emptyList(),
) {
    val primary: Reading? get() = readings.firstOrNull()
}

data class DtcSnapshot(
    val stored: List<Dtc>,
    val pending: List<Dtc>,
    val permanent: List<Dtc>,
    val milOn: Boolean,
    val readAt: Long = System.currentTimeMillis(),
) {
    val total: Int get() = stored.size + pending.size + permanent.size
    val all: List<Dtc> get() = stored + pending + permanent
}

/** A snapshot of engine conditions captured by the ECU at the moment a fault was stored. */
data class FreezeFrame(
    val triggerCode: String?,
    val values: List<Pair<Pid, List<Reading>>>,
)

/**
 * Owns the connection and every piece of state derived from it.
 *
 * Deliberately a single object rather than one per screen: the adapter is a single
 * half-duplex resource, so having one place that serialises access to it is what keeps
 * the dashboard polling from colliding with a code read.
 */
class ObdRepository(
    private val context: Context,
    val settings: Settings,
    private val timing: LinkTiming = LinkTiming(),
    /** Replaced in tests, so losing the connection can be tried without losing one. */
    private val openTransport: ((AdapterDevice, (String) -> Unit) -> ObdTransport)? = null,
) {

    /** How patient to be with the connection. Named so tests don't have to wait for it. */
    data class LinkTiming(
        /** Silence before the link counts as stalled. A slow older car can go several seconds. */
        val stallMs: Long = 12_000,
        val checkEveryMs: Long = 1_000,
        /** Gap before the second attempt to reopen. Doubles each time, up to [maxRetryMs]. */
        val firstRetryMs: Long = 5_000,
        val maxRetryMs: Long = 60_000,
        /** How long to keep looking for a car that has gone before waiting to be asked. */
        val giveUpAfterMs: Long = 30 * 60_000,
        val backgroundPauseMs: Long = 1_500,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var transport: ObdTransport? = null

    @Volatile
    private var elm: Elm327? = null

    /** The adapter in use, so recovery reopens this one and not merely the last one saved. */
    @Volatile
    private var device: AdapterDevice? = null

    /** A connection still being made, so that giving up on it can close it. */
    @Volatile
    private var opening: ObdTransport? = null

    /** Goes up whenever the connection is dropped or replaced, so a late one knows it is late. */
    private val generation = AtomicInteger(0)

    /**
     * Guards the adapter against interleaved use. The polling loop takes this for each
     * request, so a one-off action like reading codes simply waits its turn rather than
     * corrupting the stream.
     */
    private val adapterLock = Mutex()

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _liveData = MutableStateFlow<Map<Int, LiveValue>>(emptyMap())
    val liveData: StateFlow<Map<Int, LiveValue>> = _liveData.asStateFlow()

    private val _supportedPids = MutableStateFlow<Set<Int>>(emptySet())
    val supportedPids: StateFlow<Set<Int>> = _supportedPids.asStateFlow()

    private val _vehicleInfo = MutableStateFlow<VehicleInfo?>(null)
    val vehicleInfo: StateFlow<VehicleInfo?> = _vehicleInfo.asStateFlow()

    private val _dtcs = MutableStateFlow<DtcSnapshot?>(null)
    val dtcs: StateFlow<DtcSnapshot?> = _dtcs.asStateFlow()

    private val _readiness = MutableStateFlow<Readiness?>(null)
    val readiness: StateFlow<Readiness?> = _readiness.asStateFlow()

    private val _freezeFrame = MutableStateFlow<FreezeFrame?>(null)
    val freezeFrame: StateFlow<FreezeFrame?> = _freezeFrame.asStateFlow()

    private val _monitorTests = MutableStateFlow<List<MonitorTest>>(emptyList())
    val monitorTests: StateFlow<List<MonitorTest>> = _monitorTests.asStateFlow()

    /** Requests per second actually achieved, which varies hugely between adapters. */
    private val _pollRate = MutableStateFlow(0.0)
    val pollRate: StateFlow<Double> = _pollRate.asStateFlow()

    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    /**
     * Non-zero while a one-off read (fault codes, freeze frame, service 06) is running.
     *
     * Without this, a foreground read merely competes with the dashboard's polling loop
     * for [adapterLock] and ends up interleaved one-for-one with it. The mutex keeps that
     * correct but not fast: a freeze frame is twenty requests, so interleaving doubles it
     * to forty round trips, and on a BLE adapter managing five a second that is the
     * difference between four seconds and eight. Pausing the loop for the duration costs
     * a moment of stale gauges and halves the wait.
     *
     * Counted rather than boolean because these operations nest — clearing codes re-reads
     * them afterwards — and a plain flag would be cleared by the inner call while the
     * outer one was still going.
     */
    private val exclusiveDepth = AtomicInteger(0)

    /**
     * Runs [block] with the polling loop held off, publishing [label] as the busy state.
     */
    private suspend fun <T> exclusive(label: String, block: suspend () -> T): T {
        exclusiveDepth.incrementAndGet()
        _busy.value = label
        try {
            return block()
        } finally {
            if (exclusiveDepth.decrementAndGet() == 0) _busy.value = null
        }
    }

    val tripLogger = TripLogger(context)
    val garage = Garage(context)

    private val abnormalMonitor = AbnormalReadingMonitor()

    /** Everything currently reading wrongly, plus what has recovered, for the Health screen. */
    private val _findings = MutableStateFlow<List<Abnormality>>(emptyList())
    val findings: StateFlow<List<Abnormality>> = _findings.asStateFlow()

    /** The warning lights and stored-fault count the ECU is reporting right now. */
    private val _warnings = MutableStateFlow<WarningState?>(null)
    val warnings: StateFlow<WarningState?> = _warnings.asStateFlow()

    private var lastWarningState: WarningState? = null
    private var lastWarningCheck = 0L

    /**
     * Whether data is actually flowing, as distinct from whether a socket is open.
     *
     * These are not the same thing and treating them as the same is what let the app sit
     * showing a frozen dashboard. Bluetooth will happily hold a socket open to an adapter
     * that has stopped answering — walk out of range, or leave the car long enough for the
     * ECU to go to sleep, and every read times out while the connection still reports
     * itself as up. Nothing on screen changed, so nothing looked wrong.
     */
    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    @Volatile
    private var lastGoodRead = 0L
    private var recoveryJob: Job? = null
    private var watchJob: Job? = null
    private var identifyJob: Job? = null

    /** Set while a recovery is running, which also holds polling off so they can't collide. */
    private val recovering = AtomicBoolean(false)

    /** How many readings have been checked, so "nothing unusual" can say out of how many. */
    private val _checkedCount = MutableStateFlow(0)
    val checkedCount: StateFlow<Int> = _checkedCount.asStateFlow()

    /** Set when the last attempt to read fault codes failed, which is not "no faults". */
    private val _codeReadFailed = MutableStateFlow(false)
    val codeReadFailed: StateFlow<Boolean> = _codeReadFailed.asStateFlow()

    /** Things that happened before the car was identified, waiting to be filed under it. */
    private val unfiled = mutableListOf<VehicleHistoryEvent>()
    private val loadEstimator = LoadEstimator()

    /** The estimate's confidence and inputs, for the tile to state alongside the number. */
    private val _loadEstimate = MutableStateFlow<LoadEstimator.Estimate?>(null)
    val loadEstimate: StateFlow<LoadEstimator.Estimate?> = _loadEstimate.asStateFlow()

    /** The car currently plugged in, once it has been identified. */
    private val _currentVehicle = MutableStateFlow<Vehicle?>(null)
    val currentVehicle: StateFlow<Vehicle?> = _currentVehicle.asStateFlow()

    /** Cleared on each connection, so one reading is kept per session. */
    private var odometerRecorded = false

    private var pollJob: Job? = null

    /** What the visible screen wants read. */
    @Volatile
    private var pollTargets: List<Int> = emptyList()

    /**
     * How hard to work the adapter.
     *
     * Never simply off while connected. Stopping whenever a screen without gauges was open
     * meant opening Health switched off the monitoring Health was reporting on.
     */
    private enum class Pace { LIVE, BACKGROUND, PAUSED }

    @Volatile
    private var pace = Pace.BACKGROUND

    /** The terminal may have changed the adapter's settings under the app. */
    @Volatile
    private var settingsDisturbed = false

    /** Round-robin position in the list of readings that have a rule but no gauge. */
    private var watchIndex = 0

    /** Parameters that have given at least one value other than padding. */
    private val seenReal: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /**
     * PIDs the car claimed to support but which then returned nothing. Some ECUs
     * over-report; polling them forever would waste a third of the available bandwidth.
     */
    private val deadPids: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** When each retired PID may be tried again. */
    private val retiredAt = ConcurrentHashMap<Int, Long>()

    /**
     * PIDs the car answers with saturated bytes every single time.
     *
     * Distinct from [deadPids], which is about a parameter that fails to answer. This is a
     * parameter that answers confidently and wrongly, which is worse: FF decodes to a
     * perfectly legal full-scale value, so the gauge shows a number rather than a gap and
     * nothing about it looks broken.
     *
     * Not retried during a session. Unlike a dropped reply, which may be the bus being
     * busy, this does not change while the engine is running — and bringing the gauge back
     * every minute to show 100% again would be worse than leaving it out.
     */
    private val unsupportedPids: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val saturatedCounts = ConcurrentHashMap<Int, Int>()
    private val failureCounts = ConcurrentHashMap<Int, Int>()

    /**
     * Counts readings of calculated load that the engine cannot possibly be producing.
     *
     * An engine idling in a stationary car is not at [IMPLAUSIBLE_LOAD_PERCENT] of what it
     * can do, whatever the reason the car says so. The app doesn't claim to know the reason.
     */
    private var implausibleLoadReads = 0

    /** Set once calculated load has been ruled unusable, for the note on the gauge. */
    private val _loadUnusableReason = MutableStateFlow<String?>(null)
    val loadUnusableReason: StateFlow<String?> = _loadUnusableReason.asStateFlow()

    /** Jobs that borrow the adapter: control unit scans, battery test. */
    val service = CarService(
        scope = scope,
        borrow = { label, block ->
            val session = elm
            // Not while reconnecting either: until the car has been identified again, the
            // results on screen may belong to a different one.
            if (session == null || transport?.isConnected != true || recovering.get()) false else {
                exclusive(label) { adapterLock.withLock { block(session) } }
                true
            }
        },
        isSimulated = { transport is DemoTransport },
        record = { type, title, detail -> file(type, title, detail) },
    )

    // ---------------------------------------------------------------------------------
    // Connection
    // ---------------------------------------------------------------------------------

    suspend fun connect(device: AdapterDevice) {
        disconnect()
        val mine = generation.get()
        this.device = device
        val opened = openLink(device) { if (generation.get() == mine) _connectionState.value = it }
        if (opened && generation.get() == mine) begin(device)
    }

    /**
     * Opens the adapter and gets it talking to the car.
     *
     * Shared by the first connection and by recovery. It touches only the link itself,
     * never the readings, the recovery or what the screens show, because recovery calling
     * something that reset all of that is how it used to cancel itself half way through.
     */
    private suspend fun openLink(device: AdapterDevice, report: (ConnectionState) -> Unit): Boolean {
        val mine = generation.get()
        report(ConnectionState.Connecting("Opening ${device.name}"))
        val onStep = { step: String -> report(ConnectionState.Connecting(step)) }

        val newTransport = openTransport?.invoke(device, onStep) ?: when (device.kind) {
            AdapterKind.BLE -> BleTransport(context, device)
            AdapterKind.CLASSIC_BLUETOOTH -> ClassicBtTransport(context, device).apply { onProgress = onStep }
            AdapterKind.WIFI -> {
                val host = device.address.substringBefore(':', WifiTransport.DEFAULT_HOST)
                val port = device.address.substringAfter(':', "").toIntOrNull() ?: WifiTransport.DEFAULT_PORT
                WifiTransport(host, port)
            }
            AdapterKind.DEMO -> DemoTransport()
        }

        opening = newTransport

        // A backstop over the whole opening phase. Each transport bounds its own attempts,
        // but a stall anywhere in here used to leave the UI on "Opening" with no timeout and
        // no way back, which is indistinguishable from the app having crashed.
        try {
            withTimeout(OPEN_TIMEOUT_MS) { newTransport.connect() }
        } catch (e: TimeoutCancellationException) {
            runCatching { newTransport.close() }
            report(ConnectionState.Failed(
                "${device.name} didn't respond within ${OPEN_TIMEOUT_MS / 1000} seconds.\n\n" +
                    "Check the adapter is plugged in and its light is on — the OBD socket " +
                    "has no power until the ignition is at position II.",
                device.name,
            ))
            return false
        } catch (e: CancellationException) {
            runCatching { newTransport.close() }
            throw e
        } catch (e: Exception) {
            runCatching { newTransport.close() }
            report(ConnectionState.Failed(e.message ?: "Couldn't open ${device.name}", device.name))
            return false
        }

        val session = Elm327(newTransport, scope)
        val init = try {
            session.start()
            adapterLock.withLock { session.initialise(onStep) }.also {
                // Setting up shrugs off individual failures, being cancelled among them.
                currentCoroutineContext().ensureActive()
                if (generation.get() != mine) throw CancellationException("Replaced by a newer connection")
            }
        } catch (e: CancellationException) {
            session.stop()
            newTransport.close()
            throw e
        } catch (e: Exception) {
            session.stop()
            newTransport.close()
            report(ConnectionState.Failed(
                e.message ?: "The adapter didn't respond to setup commands", device.name,
            ))
            return false
        }

        // Published only once it is set up, so nothing else can use it half configured.
        transport = newTransport
        elm = session
        opening = null
        settings.lastDevice = Settings.SavedDevice(device.name, device.address, device.kind)

        if (!init.success) {
            // The adapter is alive but the car isn't answering. Stay connected: the user
            // can still use the terminal, and turning the ignition on may be all it needs.
            report(ConnectionState.Failed(init.message ?: "Couldn't talk to the vehicle", device.name))
            return false
        }

        report(ConnectionState.Connected(device.name, device.kind, init.adapter, init.protocol))
        _vehicleInfo.value = (_vehicleInfo.value ?: VehicleInfo()).copy(
            protocol = init.protocol,
            adapter = init.adapter,
            batteryVoltage = init.batteryVoltage,
        )
        lastGoodRead = System.currentTimeMillis()
        return true
    }

    /** Starts everything that runs for as long as the car is connected. */
    private fun begin(device: AdapterDevice) {
        _link.value = LinkState.Live
        identifyJob = scope.launch { learnTheCar(device) }
        pollJob = scope.launch { pollLoop() }
        watchJob = scope.launch { watchLoop() }
    }

    private suspend fun learnTheCar(device: AdapterDevice) {
        discoverSupportedPids()
        // Identifying needs the VIN, so this waits for the service 09 read rather
        // than racing it — a car filed under "unidentified" and then again under its
        // VIN would split its own history in two.
        refreshVehicleInfo()
        adopt(identify(device))
    }

    /**
     * Which car this is.
     *
     * When the car's identity couldn't be *read* (as opposed to the car having none), the
     * car last seen on this adapter is a far better guess than a new one.
     */
    private fun identify(device: AdapterDevice): Vehicle {
        if (identityReadFailed) {
            settings.lastCarFor(device.address)?.let { garage.vehicle(it) }?.let { return it }
        }
        return garage.identify(_vehicleInfo.value, device.address).also {
            if (!identityReadFailed) settings.rememberCar(device.address, it.key)
        }
    }

    /** Makes [vehicle] the current one and files anything that was waiting to know whose it was. */
    private fun adopt(vehicle: Vehicle) {
        _currentVehicle.value = vehicle
        // The diagnostic rules cannot judge this car until they know what has been
        // changed on it, and that is only knowable once the car has been identified.
        applyModifications()
        synchronized(unfiled) {
            unfiled.forEach { garage.record(vehicle.key, it) }
            unfiled.clear()
        }
    }

    /** Writes to the current car's history, or holds it until the car is known. */
    private fun file(type: EventType, title: String, detail: String, at: Long = System.currentTimeMillis()) {
        val event = VehicleHistoryEvent(at, type, title, detail)
        val vehicle = _currentVehicle.value
        if (vehicle != null) {
            garage.record(vehicle.key, event)
        } else if (device != null) {
            synchronized(unfiled) { if (unfiled.size < MAX_UNFILED) unfiled += event }
        }
    }

    /** Lets go of the adapter and nothing else. */
    private fun closeLink() {
        elm?.stop()
        elm = null
        transport?.close()
        transport = null
    }

    fun disconnect() {
        generation.incrementAndGet()
        device = null
        listOf(pollJob, watchJob, identifyJob, recoveryJob).forEach { it?.cancel() }
        pollJob = null
        watchJob = null
        identifyJob = null
        recoveryJob = null
        recovering.set(false)
        opening?.close()
        opening = null
        closeLink()
        forgetTheCar()
        _pollRate.value = 0.0
        _link.value = LinkState.Idle
        _connectionState.value = ConnectionState.Disconnected
    }

    /**
     * Clears everything that belongs to one particular car.
     *
     * All of it, including fault codes. Leaving those behind put the last car's faults on
     * the next car's dashboard, and into its report and history.
     */
    private fun forgetTheCar() {
        service.reset()
        deadPids.clear()
        retiredAt.clear()
        unsupportedPids.clear()
        saturatedCounts.clear()
        failureCounts.clear()
        seenReal.clear()
        odometerRecorded = false
        loadEstimator.reset()
        _loadEstimate.value = null
        implausibleLoadReads = 0
        _loadUnusableReason.value = null
        lastWarningState = null
        lastWarningCheck = 0L
        _warnings.value = null
        abnormalMonitor.reset()
        _findings.value = emptyList()
        _checkedCount.value = 0
        _liveData.value = emptyMap()
        _supportedPids.value = emptySet()
        _vehicleInfo.value = null
        _dtcs.value = null
        _codeReadFailed.value = false
        _freezeFrame.value = null
        _readiness.value = null
        _monitorTests.value = emptyList()
        _currentVehicle.value = null
        synchronized(unfiled) { unfiled.clear() }
    }

    val isConnected: Boolean
        get() = transport?.isConnected == true

    // ---------------------------------------------------------------------------------
    // Capability discovery
    // ---------------------------------------------------------------------------------

    /**
     * Walks the support bitmaps to learn which PIDs this car implements.
     *
     * Each bitmap's last bit says whether the next block exists, so the walk stops as
     * soon as a car says it has no more — asking anyway just wastes time on slow adapters.
     */
    suspend fun discoverSupportedPids() {
        val session = elm ?: return
        val supported = mutableSetOf<Int>()

        exclusive("Checking what this car supports") {
            for (base in PidRegistry.SUPPORT_PIDS) {
                // Every unit's list, joined. Taking one unit's marked the engine's own
                // readings "not reported" whenever a smaller unit answered as well.
                var replies: List<IntArray>? = null
                for (attempt in 0 until SUPPORT_ATTEMPTS) {
                    replies = adapterLock.withLock { session.obdFromEveryUnit(0x01, base) }
                        ?.filter { it.size >= 4 }?.ifEmpty { null }
                    if (replies != null) break
                }
                if (replies == null) break
                replies.forEach { supported += ObdParser.decodeSupportedPids(it, base) }
                // Bit 0 of the last byte means "the next block of 32 PIDs is described too".
                if (replies.none { it[3] and 0x01 != 0 }) break
            }
        }

        if (elm !== session) return
        // Nothing came back. That is "don't know", and publishing it as an answer labelled
        // every gauge "not reported by this car".
        if (supported.isEmpty()) return
        supported += PidRegistry.SUPPORT_PIDS.first()
        _supportedPids.value = supported
        Log.i(TAG, "Car supports ${supported.size} PIDs")

        // Deliberately does not touch the saved dashboard.
        //
        // It used to overwrite it here, dropping anything this car did not advertise. That
        // destroys a preference to describe a fact about one vehicle: plug into a car that
        // does not report battery voltage and the voltage gauge is deleted for good, from
        // every car, with no way to tell it ever existed. It is also acting on a claim this
        // very app distrusts elsewhere — the support bitmap over-reports, which is why a
        // parameter can be advertised and answer nothing but padding.
        //
        // The supported set is published instead, and the dashboard uses it to say "not
        // reported by this car" on a tile rather than removing it.
    }

    // ---------------------------------------------------------------------------------
    // Live polling
    // ---------------------------------------------------------------------------------

    /** Reads [pids] as fast as the adapter allows, because a screen is showing them. */
    fun startPolling(pids: List<Int>) {
        pollTargets = pids.filter { PidRegistry.isPollable(it) }.distinct()
        lastGoodRead = maxOf(lastGoodRead, System.currentTimeMillis() - timing.stallMs / 2)
        pace = Pace.LIVE
    }

    /** No gauges on screen. Keep watching the car, gently. */
    fun watchInBackground() {
        pace = Pace.BACKGROUND
    }

    /** Leave the adapter alone entirely, because somebody is typing commands to it. */
    fun pausePolling() {
        pace = Pace.PAUSED
    }

    /** One pass at a time over whatever is wanted, for as long as the car is connected. */
    private suspend fun pollLoop() {
        var samples = 0
        var pass = 0
        var window = System.currentTimeMillis()

        while (currentCoroutineContext().isActive) {
            val session = elm
            val live = pace == Pace.LIVE || tripLogger.isLogging.value
            if (session == null || transport?.isConnected != true || pace == Pace.PAUSED ||
                recovering.get() || exclusiveDepth.get() > 0
            ) {
                _pollRate.value = 0.0
                delay(POLL_YIELD_MS)
                continue
            }

            // One bad pass must not end monitoring for the rest of the drive.
            try {
                if (settingsDisturbed) {
                    settingsDisturbed = false
                    adapterLock.withLock { session.initialise() }
                }
                giveRetiredAnotherChance()
                for (pid in thisPass(pass, live)) {
                    // Hand over at once when something else needs the adapter.
                    if (exclusiveDepth.get() > 0 || recovering.get()) break
                    readAndStore(session, pid)
                    samples++
                }
                // Answered by the adapter itself, so it costs the car's network nothing.
                // On the passes that also ask for engine speed, which decides what it means.
                if (!live || pass % 4 == 2) readAdapterVoltage(session)
                // The engine light, checked without being asked.
                checkWarningLights(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Reading pass failed: ${e.message}")
            }
            pass++

            val now = System.currentTimeMillis()
            val elapsed = now - window
            if (elapsed >= 1000) {
                _pollRate.value = samples * 1000.0 / elapsed
                samples = 0
                window = now
            }
            delay(if (live) 10 else timing.backgroundPauseMs)
        }
    }

    /**
     * What to read this time round.
     *
     * The gauges on screen every pass, slow-moving ones every fourth, plus one reading that
     * has a rule but no gauge. Without that last part a default dashboard only ever checked
     * coolant, revs and voltage, while the Health screen said nothing was unusual.
     */
    private fun thisPass(pass: Int, live: Boolean): List<Int> {
        val known = _supportedPids.value
        fun usable(pid: Int) = pid !in deadPids && pid !in unsupportedPids && (known.isEmpty() || pid in known)

        val shown = if (live) withLoadInputs(pollTargets) else emptyList()
        val onScreen = shown.filter { usable(it) && (it !in SLOW_MOVING || pass % 4 == 0) }
        val context = if (!live || pass % 4 == 2) CONTEXT_PIDS.filter { usable(it) && it !in shown } else emptyList()
        // Engine speed is always asked for, supported or not: it is how the app knows
        // whether the car is there at all.
        val heartbeat = if (onScreen.isEmpty() && context.isEmpty()) listOf(PID_RPM) else emptyList()
        return (onScreen + context + listOfNotNull(nextWatched(pass, live, shown) { usable(it) }) + heartbeat).distinct()
    }

    private fun nextWatched(pass: Int, live: Boolean, shown: List<Int>, usable: (Int) -> Boolean): Int? {
        // Before the car has said what it has, asking for things it may not have only slows
        // down the gauges somebody is looking at.
        if (_supportedPids.value.isEmpty() || (live && pass % 4 != 1)) return null
        val watched = AbnormalReadingMonitor.RULED.filter {
            PidRegistry.isPollable(it) && usable(it) && it !in shown && it !in CONTEXT_PIDS
        }
        return watched.getOrNull(watchIndex++ % watched.size.coerceAtLeast(1))
    }

    /** Give retired parameters another go periodically, rather than writing them off. */
    private fun giveRetiredAnotherChance() {
        val now = System.currentTimeMillis()
        retiredAt.entries.filter { now - it.value >= RETIRE_RETRY_MS }.forEach {
            deadPids -= it.key
            failureCounts.remove(it.key)
            retiredAt.remove(it.key)
        }
    }

    // ---------------------------------------------------------------------------------
    // Staying alive
    // ---------------------------------------------------------------------------------

    /**
     * Notices when the car stops answering, whatever the reason.
     *
     * Runs on its own clock rather than at the end of each polling pass. When the Bluetooth
     * link actually dropped, the polling loop skipped its pass, and with it the check that
     * would have noticed.
     */
    private suspend fun watchLoop() {
        var lastTick = System.currentTimeMillis()
        while (currentCoroutineContext().isActive) {
            delay(timing.checkEveryMs)
            val now = System.currentTimeMillis()
            // The phone was asleep, not the car. Give it a fair chance to answer first.
            if (now - lastTick > timing.checkEveryMs + SLEPT_MS) lastGoodRead = now
            lastTick = now
            if (recovering.get()) continue

            val connected = transport?.isConnected == true
            if (connected && (exclusiveDepth.get() > 0 || pace == Pace.PAUSED)) {
                // Something else is using the adapter, so silence means nothing. The clock
                // starts again when it finishes.
                lastGoodRead = now
                continue
            }
            val silence = now - lastGoodRead
            when {
                !connected -> startRecovery("The Bluetooth connection dropped.")
                silence < timing.stallMs -> _link.value = LinkState.Live
                else -> {
                    _link.value = LinkState.Stalled(since = lastGoodRead, lastReadingAt = lastGoodRead)
                    startRecovery("The car stopped answering.")
                }
            }
        }
    }

    private fun startRecovery(reason: String) {
        val target = device ?: return
        if (!recovering.compareAndSet(false, true)) return
        recoveryJob = scope.launch {
            try {
                recover(target, reason)
            } finally {
                recovering.set(false)
            }
        }
    }

    /**
     * Gets readings flowing again, trying the cheap things first.
     *
     * Ask again; put the car's protocol back; then close and reopen the connection, waiting
     * longer between each try. It keeps looking for half an hour, because the usual reason
     * for losing the car is walking into the shop, and the usual fix is walking back.
     *
     * Polling is held off throughout, so nothing else is talking to the adapter meanwhile.
     */
    private suspend fun recover(target: AdapterDevice, reason: String) {
        val startedAt = System.currentTimeMillis()
        file(EventType.COMMS, "Connection interrupted", reason)

        if (transport?.isConnected == true) {
            _link.value = LinkState.Recovering(1, "Asking the car again")
            if (carAnswers()) return recovered("Answered when asked again.")
            _link.value = LinkState.Recovering(2, "Reselecting the car's protocol")
            if (elm?.let { adapterLock.withLock { it.reselectProtocol() } } == true) {
                return recovered("Answered after reselecting the protocol.")
            }
        }

        var attempt = 3
        var wait = timing.firstRetryMs
        while (System.currentTimeMillis() - startedAt < timing.giveUpAfterMs) {
            _link.value = LinkState.Recovering(attempt, "Reopening the connection")
            closeLink()
            val opened = openLink(target) { state ->
                // The step is worth showing. The state isn't: moving away from Connected
                // would throw the driver off the dashboard for every dropped second.
                if (state is ConnectionState.Connecting) _link.value = LinkState.Recovering(attempt, state.step)
                if (state is ConnectionState.Connected) _connectionState.value = state
            }
            if (opened) {
                recovered("Reconnected on attempt $attempt.")
                confirmSameCar(target)
                return
            }
            _link.value = LinkState.Waiting(System.currentTimeMillis() + wait)
            delay(wait)
            wait = (wait * 2).coerceAtMost(timing.maxRetryMs)
            attempt++
        }

        closeLink()
        _link.value = LinkState.Lost(reason)
        file(
            EventType.COMMS, "Connection lost",
            "Kept trying for ${timing.giveUpAfterMs / 60_000} minutes. Tap Reconnect when you're back at the car.",
        )
    }

    private suspend fun carAnswers(): Boolean {
        val session = elm ?: return false
        return adapterLock.withLock { session.obd(0x01, PID_RPM, expectedResponses = 1) }.isSuccess
    }

    private suspend fun recovered(how: String) {
        // Readings that were given up on may only have failed because the link was failing.
        deadPids.clear()
        retiredAt.clear()
        failureCounts.clear()
        lastGoodRead = System.currentTimeMillis()
        lastWarningCheck = 0L
        _link.value = LinkState.Live
        file(EventType.COMMS, "Connection restored", how)
        if (_supportedPids.value.isEmpty()) discoverSupportedPids()
    }

    /**
     * After reopening, checks it is still the same car.
     *
     * The same adapter can be moved to another one while the app is looking for the first,
     * and carrying on would file one car's faults under the other.
     */
    private suspend fun confirmSameCar(target: AdapterDevice) {
        val before = _currentVehicle.value ?: return learnTheCar(target)
        val info = refreshVehicleInfo()
        // Only a different answer means a different car. Not getting one, or getting less of
        // one than before, is an ordinary thing for a car that has only just woken up.
        val calibration = info?.calibrationIds?.firstOrNull { it.isNotBlank() }
        val different = when {
            info == null || identityReadFailed -> false
            before.vin != null -> info.vin != null && info.vin != before.vin
            info.vin != null || calibration != null -> !garage.isSameCar(before, info)
            else -> false
        }
        if (different) {
            forgetTheCar()
            learnTheCar(target)
        }
    }

    /**
     * Applies the current car's list of changed parts to the diagnostic rules, straight
     * away rather than at the next connection.
     */
    fun applyModifications() {
        val key = _currentVehicle.value?.key ?: return
        garage.vehicle(key)?.let { _currentVehicle.value = it }
        abnormalMonitor.setModifications(garage.modificationsFor(key))
        _findings.value = abnormalMonitor.findings
    }

    /** Which declared part accounts for a fault code, in words, or null when none does. */
    fun explain(code: String): String? {
        val mods = garage.modificationsFor(_currentVehicle.value?.key)
        val (mod, component) = mods.explains(code) ?: return null
        return mods.describe(mod, component)
    }

    /** Starts trying again now, without waiting for the app to get round to it. */
    fun reconnect(reason: String = "Reconnect was tapped.") {
        if (device == null) return
        scope.launch {
            recoveryJob?.cancelAndJoin()
            if (watchJob?.isActive != true) return@launch
            startRecovery(reason)
        }
    }

    /** The app is back on screen. If it had stopped looking for the car, look now. */
    fun onAppVisible() {
        if (_link.value is LinkState.Lost || _link.value is LinkState.Waiting) reconnect("The app was opened again.")
    }

    // ---------------------------------------------------------------------------------
    // Warning lights
    // ---------------------------------------------------------------------------------

    /**
     * Reads the malfunction indicator lamp and stored-fault count, and records changes.
     *
     * Service 01 PID 01 carries both: the top bit of the first byte is the lamp, the rest
     * of that byte is how many faults are stored. It costs one request, so it is checked on
     * a timer rather than only when somebody presses "read codes" — which is the difference
     * between the app noticing a light come on while it was running and never noticing at
     * all.
     *
     * Only transitions are recorded. A light that has been on for a fortnight is one event,
     * not one every thirty seconds.
     */
    private suspend fun checkWarningLights(session: Elm327, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastWarningCheck < WARNING_CHECK_MS) return
        lastWarningCheck = now

        val status = readStatus(session) ?: return
        lastGoodRead = System.currentTimeMillis()
        noteFuel(status)

        val state = WarningState(
            milOn = status[0] and 0x80 != 0,
            storedCount = status[0] and 0x7F,
        )
        _warnings.value = state

        val previous = lastWarningState
        lastWarningState = state
        if (previous == null) {
            // First look of the session. A light already on is still worth saying, because
            // the driver may not have noticed it either.
            if (state.milOn) {
                recordWarning(
                    "Engine management light is on",
                    "The ECU is reporting ${state.storedCount} stored fault" +
                        (if (state.storedCount == 1) "" else "s") +
                        ". Read the codes to see what it is.",
                )
            }
            return
        }

        if (state.milOn && !previous.milOn) {
            recordWarning(
                "Engine management light came on",
                "It lit while the app was connected, so whatever caused it happened just " +
                    "now. The ECU is reporting ${state.storedCount} stored fault" +
                    (if (state.storedCount == 1) "" else "s") + ".",
            )
            // A new light means new codes, and reading them now captures the freeze frame
            // while the conditions that set it are still current.
            scope.launch { runCatching { refreshDtcs() } }
        } else if (!state.milOn && previous.milOn) {
            recordWarning(
                "Engine management light went out",
                "The ECU has stopped reporting an active fault. On most cars a light goes " +
                    "out by itself after several clean journeys, which means the fault has " +
                    "not recurred — not that it is fixed.",
            )
        } else if (state.storedCount > previous.storedCount) {
            recordWarning(
                "New fault stored",
                "The stored fault count went from ${previous.storedCount} to " +
                    "${state.storedCount} while the app was connected.",
            )
            scope.launch { runCatching { refreshDtcs() } }
        }
    }

    private fun recordWarning(title: String, detail: String) = file(EventType.WARNING, title, detail)

    /** Service 01 PID 01 from every unit that answers, joined into one. */
    private suspend fun readStatus(session: Elm327): IntArray? =
        adapterLock.withLock { session.obdFromEveryUnit(0x01, 0x01) }?.let { Readiness.combine(it) }

    /**
     * Works out whether this is a diesel, when the car gives enough to be sure.
     *
     * The flag for "diesel" was only added to the standard later, so on an older car its
     * absence proves nothing. Fuel trims do: only a petrol engine has them. When neither
     * settles it, the rules that depend on it stay quiet.
     */
    private fun noteFuel(status: IntArray) {
        val fuel = _vehicleInfo.value?.fuelType.orEmpty()
        when {
            status.getOrElse(1) { 0 } and 0x08 != 0 || fuel.contains("diesel", ignoreCase = true) ->
                abnormalMonitor.setDiesel(true)
            0x06 in _supportedPids.value -> abnormalMonitor.setDiesel(false)
        }
    }

    private suspend fun readAndStore(session: Elm327, pidId: Int) {
        val definition = PidRegistry[pidId] ?: return
        val result = adapterLock.withLock {
            session.obd(0x01, pidId, expectedResponses = 1)
        }

        if (!result.isSuccess) {
            // Without it nobody knows whether the engine is running, and guessing is what
            // turned an ordinary key-off into a dead alternator.
            if (pidId == PID_RPM) abnormalMonitor.engineUnknown()
            if (result.error == ObdError.NOT_CONNECTED) return
            // NO_DATA on a PID the car claimed to support means it over-reported.
            // Retire it after a few tries rather than burning bandwidth forever.
            val count = (failureCounts[pidId] ?: 0) + 1
            failureCounts[pidId] = count
            if (count >= MAX_PID_FAILURES) {
                deadPids += pidId
                retiredAt[pidId] = System.currentTimeMillis()
                dropReading(pidId)
                Log.i(TAG, "Retiring PID ${definition.hex} after $count failures")
            }
            return
        }

        // Something came back, so the link is alive whatever the value turns out to be.
        lastGoodRead = System.currentTimeMillis()
        failureCounts.remove(pidId)

        // A parameter pinned to full scale forever is a stub, not a sensor.
        //
        // FF is what an ECU pads with and what many older ones return for something they
        // report as supported but never implemented. Decoded, it is a legal maximum —
        // 100% engine load, 255 kPa, 1.0 lambda — so it renders as a confident reading
        // and the gauge looks like it is working.
        //
        // The discriminator is persistence, not the value. A real reading can touch full
        // scale; a genuine 100% load happens under hard acceleration. What never happens
        // is full scale on twenty consecutive reads, roughly twenty seconds, spanning
        // idle and cruise alike. That is the case being caught here.
        val padding = result.data.isNotEmpty() && result.data.all { it == 0xFF } && pidId !in COUNTERS
        if (padding) {
            val saturated = (saturatedCounts[pidId] ?: 0) + 1
            saturatedCounts[pidId] = saturated
            if (saturated >= MAX_SATURATED_READS) {
                unsupportedPids += pidId
                saturatedCounts.remove(pidId)
                dropReading(pidId)
                Log.i(
                    TAG,
                    "Treating PID ${definition.hex} (${definition.name}) as unsupported: " +
                        "answered full-scale $saturated times running",
                )
                return
            }
            // Never yet anything but full scale, so there is no reason to believe this one.
            // Judging it anyway put a 215 °C oil temperature in a car's permanent history.
            // Nor for a temperature, ever: full scale there is a couple of hundred degrees.
            if (pidId !in seenReal || pidId in TEMPERATURES) return
        } else {
            saturatedCounts.remove(pidId)
            seenReal += pidId
        }

        // More than one unit can report these, and the gearbox's zero isn't the engine's speed.
        val data = if (pidId == PID_RPM || pidId == PID_SPEED) {
            ObdParser.parsePerEcu(result.raw, 0x01, pidId)
                .filterNot { reply -> reply.all { it == 0xFF } }
                .maxByOrNull { reply -> reply.fold(0) { a, b -> a * 256 + b } } ?: result.data
        } else {
            result.data
        }
        val readings = definition.decode(data)
        if (readings.isEmpty()) return

        // The odometer is worth keeping outside the car, because the car keeps no history
        // of it — only the current number. Recorded once a session rather than on every
        // read, since it changes by a tenth of a kilometre at a time and a log of that
        // would be noise.
        if (pidId == PID_ODOMETER && !odometerRecorded) {
            readings.firstOrNull()?.value?.takeIf { it > 0 }?.let { km ->
                _currentVehicle.value?.let { vehicle ->
                    odometerRecorded = true
                    recordMileage(vehicle, km)
                }
            }
        }

        val now = System.currentTimeMillis()

        // A reading outside its healthy range is worth a dated note in the car's history,
        // whether or not the ECU ever considers it bad enough to store a code.
        readings.firstOrNull()?.let { primary -> judge(pidId, primary.value, now) }

        _liveData.update { current ->
            val previous = current[pidId]
            val history = ((previous?.history ?: emptyList()) + readings.first().value.toFloat())
                .takeLast(HISTORY_POINTS)
            current + (pidId to LiveValue(pidId, readings, now, history))
        }

        tripLogger.record(pidId, definition, readings, now)

        // Only stands in when the car will not give a real one — either it never advertised
        // the parameter, or it advertised it and answers nothing but padding.
        if (pidId == PID_LOAD) checkLoadIsPlausible(readings.first().value)

        if (realLoadMissing() && drivesLoadEstimate(pidId, readings.first().value, now)) {
            updateLoadEstimate(now)
        }
    }

    /**
     * Takes a reading off the screen once it is no longer being read.
     *
     * Leaving the last value there made a gauge freeze on a number that looked current, and
     * left any fault raised from it open for the rest of the session.
     */
    private fun dropReading(pidId: Int) {
        _liveData.update { it - pidId }
        abnormalMonitor.forget(pidId)
        _findings.value = abnormalMonitor.findings
    }

    /**
     * Rules calculated load out when the engine cannot be producing what the ECU reports.
     *
     * The test is a stationary car at idle. Nothing an engine does at 800 rpm with the
     * handbrake on is nearly all of what it is capable of, so a reading that says otherwise
     * is not describing load. It takes several consecutive readings rather than one,
     * because a single sample could land during a blip of throttle.
     */
    private fun checkLoadIsPlausible(percent: Double) {
        if (PID_LOAD in unsupportedPids) return

        val rpm = _liveData.value[PID_RPM]?.primary?.value
        val speed = _liveData.value[PID_SPEED]?.primary?.value
        if (!isParkedIdle(rpm, speed)) return

        if (percent < IMPLAUSIBLE_LOAD_PERCENT) {
            implausibleLoadReads = 0
            return
        }

        implausibleLoadReads++
        if (implausibleLoadReads < IMPLAUSIBLE_LOAD_READS) return

        unsupportedPids += PID_LOAD
        _liveData.update { it - PID_LOAD }
        _loadUnusableReason.value =
            "This car reported ${"%.0f".format(java.util.Locale.UK, percent)}% load at idle, " +
                "which no engine can do, so the app isn't using that figure. The load gauge " +
                "is worked out from other readings instead; it says which underneath."
        Log.i(TAG, "Calculated load ruled unusable: $percent% at ${rpm?.toInt()} rpm, stationary")
    }

    /**
     * Puts one reading past the diagnostic rules and files anything that changed.
     *
     * The monitor returns something only on a genuine transition — a fault confirmed after
     * several consecutive bad readings, or one cleared after several good ones — so this
     * writes at most two lines to a car's history per fault per session rather than one per
     * reading. Readings a declared modification accounts for are still recorded, marked
     * with the modification that explains them: going quiet about them would leave the
     * owner unable to tell "expected on this car" from "the app is not looking".
     */
    private fun judge(pidId: Int, value: Double, now: Long) {
        val event = abnormalMonitor.observe(pidId, value)
        _findings.value = abnormalMonitor.findings
        _checkedCount.value = abnormalMonitor.checkedCount
        val abnormal = event ?: return

        val reading = "${"%.1f".format(java.util.Locale.UK, abnormal.value)} ${abnormal.unit}".trim()

        val (type, title, lead) = if (abnormal.active) {
            Triple(
                EventType.ABNORMAL,
                "${abnormal.label}: $reading",
                abnormal.explainedBy?.let { "Expected on this car — $it." }
                    ?: "${abnormal.severity.label}.",
            )
        } else {
            Triple(
                EventType.RECOVERED,
                "${abnormal.label} back to normal",
                "Was ${abnormal.severity.label.lowercase()} for " +
                    "${abnormal.durationMs / 1000} seconds across " +
                    "${abnormal.occurrences} reading${if (abnormal.occurrences == 1) "" else "s"}.",
            )
        }

        file(
            type, title,
            buildString {
                append(lead)
                abnormal.expected?.let {
                    append("\n\nExpected ${it.text} ${it.whenApplies}. Read $reading.")
                }
                append("\n\n${abnormal.message}")
                abnormal.corroboration?.let { append("\n\n$it") }
            },
            at = now,
        )
    }

    /** True once it is settled that this car will not report a usable calculated load. */
    private fun realLoadMissing(): Boolean {
        val known = _supportedPids.value
        return PID_LOAD in unsupportedPids || (known.isNotEmpty() && PID_LOAD !in known)
    }

    /**
     * Asks the adapter what the battery is doing.
     *
     * ATRV answers with a decimal and a V — "12.6V" — and clones vary in whether they pad
     * it, echo the command first, or append the prompt, so the number is picked out rather
     * than parsed positionally.
     */
    private suspend fun readAdapterVoltage(session: Elm327) {
        val raw = runCatching { adapterLock.withLock { session.command("ATRV") } }.getOrNull()
            ?: return
        val volts = BatteryTest.parseVolts(raw) ?: return
        // The car's own figure is judged when there is one, so a fault isn't filed twice.
        if (PID_VOLTAGE !in _liveData.value) {
            judge(PidRegistry.ADAPTER_VOLTAGE, volts, System.currentTimeMillis())
        }

        val pid = PidRegistry[PidRegistry.ADAPTER_VOLTAGE] ?: return
        val now = System.currentTimeMillis()
        _liveData.update { current ->
            val previous = current[PidRegistry.ADAPTER_VOLTAGE]
            val history = ((previous?.history ?: emptyList()) + volts.toFloat())
                .takeLast(HISTORY_POINTS)
            current + (PidRegistry.ADAPTER_VOLTAGE to
                LiveValue(
                    PidRegistry.ADAPTER_VOLTAGE,
                    listOf(Reading(pid.name, volts, "V")),
                    now,
                    history,
                ))
        }
    }

    /**
     * Adds what the load estimate is derived from, when the estimate is what will be shown.
     *
     * The gauge is derived from airflow, engine speed and throttle, and the driver has no
     * reason to know that — they pinned "engine load" and expect a number. Without this the
     * estimate has no inputs unless those three happen to be pinned as well, so the
     * substitute gauge sat at nothing, which looks exactly like the broken load reading it
     * exists to replace.
     *
     * Applied per pass rather than when polling starts, because a car can advertise load
     * and then answer nothing but padding — that is only discovered minutes in, long after
     * the target list was fixed.
     */
    private fun withLoadInputs(pids: List<Int>): List<Int> {
        if (PID_LOAD !in pids || !realLoadMissing()) return pids
        val known = _supportedPids.value
        return (pids + LOAD_INPUTS.filter { known.isEmpty() || it in known }).distinct()
    }

    /**
     * Publishes a derived load figure under its own name.
     *
     * Never written to [PID_LOAD]. A calculated number and a reported one must not share a
     * gauge, or there is no way to tell which is on screen — and this one carries caveats
     * the ECU's own figure does not.
     */
    /**
     * Whether this reading should move the load figure.
     *
     * Once per measurement of whatever it is being worked out from. Working it out again on
     * every reading counted one mismatched pair several times over, which was enough to get
     * past the filter meant to ignore it.
     */
    private fun drivesLoadEstimate(pidId: Int, value: Double, now: Long): Boolean {
        fun fresh(pid: Int) = _liveData.value[pid]?.let { now - it.timestamp < LOAD_INPUT_MAX_AGE_MS } == true
        return when (pidId) {
            PID_MAF -> true
            PID_MAP -> !fresh(PID_MAF)
            PID_THROTTLE -> !fresh(PID_MAF) && !fresh(PID_MAP)
            // The engine stopping is news in its own right.
            PID_RPM -> value < MIN_RUNNING_RPM
            else -> false
        }
    }

    private fun updateLoadEstimate(now: Long) {
        // Only readings from the last few seconds. Dividing a live engine speed into an
        // airflow figure from before the screen was changed made load fall as revs rose.
        fun recent(pid: Int): Double? =
            _liveData.value[pid]?.takeIf { now - it.timestamp < LOAD_INPUT_MAX_AGE_MS }?.primary?.value
        val estimate = loadEstimator.estimate(
            maf = recent(PID_MAF),
            map = recent(PID_MAP),
            rpm = recent(PID_RPM),
            intakeAirC = _liveData.value[PID_INTAKE_AIR]?.primary?.value,
            throttle = recent(PID_THROTTLE),
        ) ?: return

        _loadEstimate.value = estimate
        val pid = PidRegistry[PidRegistry.ESTIMATED_LOAD] ?: return
        val reading = Reading(pid.name, estimate.percent, "%")

        _liveData.update { current ->
            val previous = current[PidRegistry.ESTIMATED_LOAD]
            val history = ((previous?.history ?: emptyList()) + estimate.percent.toFloat())
                .takeLast(HISTORY_POINTS)
            current + (PidRegistry.ESTIMATED_LOAD to
                LiveValue(PidRegistry.ESTIMATED_LOAD, listOf(reading), now, history))
        }
    }

    /**
     * Files an odometer reading, and raises it as an event if it went backwards.
     *
     * A decrease is recorded at the severity it deserves. Barring a replaced cluster or
     * ECU, an odometer does not run backwards, and this record — kept outside the car,
     * with dates — is the only place that comparison can be made at all.
     */
    private fun recordMileage(vehicle: Vehicle, km: Double) {
        val verdict = garage.recordOdometer(vehicle.key, km)
        val miles = km * 0.621371
        val now = System.currentTimeMillis()

        when (verdict) {
            MileageVerdict.WENT_BACKWARDS -> {
                val highest = garage.odometerHistory(vehicle.key).maxByOrNull { it.km }
                garage.record(
                    vehicle.key,
                    VehicleHistoryEvent(
                        timestamp = now,
                        type = EventType.MILEAGE,
                        title = "Odometer went backwards",
                        detail = "Read ${"%,.0f".format(java.util.Locale.UK, miles)} miles, " +
                            "having previously recorded " +
                            "${"%,.0f".format(java.util.Locale.UK, (highest?.km ?: km) * 0.621371)} miles.\n\n" +
                            "An odometer does not go backwards. The innocent explanations are a " +
                            "replaced instrument cluster or engine ECU; the other one is that it " +
                            "has been altered. Either way it is worth knowing about, and the car " +
                            "cannot tell you — it stores the current number and no history.",
                    ),
                )
                Log.w(TAG, "Odometer decreased for ${vehicle.key}: $km km")
            }
            MileageVerdict.FIRST -> garage.record(
                vehicle.key,
                VehicleHistoryEvent(
                    timestamp = now,
                    type = EventType.MILEAGE,
                    title = "${"%,.0f".format(java.util.Locale.UK, miles)} miles",
                    detail = "First odometer reading recorded for this car. Later readings are " +
                        "compared against it.",
                ),
            )
            MileageVerdict.CONSISTENT -> Unit
        }
    }

    /** Reads one PID immediately, outside the polling rotation. */
    suspend fun readPid(pidId: Int): List<Reading> {
        val session = elm ?: return emptyList()
        val definition = PidRegistry[pidId] ?: return emptyList()
        val result = adapterLock.withLock {
            session.obd(0x01, pidId, expectedResponses = 1)
        }
        return if (result.isSuccess) definition.decode(result.data) else emptyList()
    }

    // ---------------------------------------------------------------------------------
    // Diagnostic trouble codes
    // ---------------------------------------------------------------------------------

    suspend fun refreshDtcs(): DtcSnapshot? {
        val session = elm
        if (session == null) {
            _codeReadFailed.value = device != null
            return null
        }
        return exclusive("Reading fault codes") {
            // Services 03, 07 and 0A are three different lists, and a car can have codes
            // in one but not the others. Reading only 03 is why some scanners miss faults.
            val listed = readDtcList(session, 0x03, DtcStatus.STORED)
            val status = readStatus(session)
            // The connection was changed meanwhile, so this is about a car that isn't here.
            if (elm !== session) return@exclusive null
            // "None" has to be confirmed. A car that is asleep says nothing to everything, and
            // that used to be shown as a clean bill of health.
            val confirmedEmpty = status != null && status[0] and 0x7F == 0
            val stored = listed?.takeIf { it.isNotEmpty() || confirmedEmpty }
            _codeReadFailed.value = stored == null
            // The read failed. Keep whatever was known before: replacing it with an empty
            // list showed a green tick for "no faults" when the truth was "no answer".
            if (stored == null) return@exclusive null
            val pending = readDtcList(session, 0x07, DtcStatus.PENDING) ?: _dtcs.value?.pending.orEmpty()
            val permanent = readDtcList(session, 0x0A, DtcStatus.PERMANENT) ?: _dtcs.value?.permanent.orEmpty()

            if (elm !== session) return@exclusive null

            val readinessData = status?.let { Readiness.decode(it) }
            readinessData?.let { _readiness.value = it }

            val snapshot = DtcSnapshot(
                stored = stored,
                pending = pending,
                permanent = permanent,
                milOn = readinessData?.milOn ?: stored.isNotEmpty(),
            )
            _dtcs.value = snapshot
            recordCodesIfChanged(snapshot)
            return@exclusive snapshot
        }
    }

    /** Null when the car couldn't be asked, which is not the same as an empty list. */
    private suspend fun readDtcList(session: Elm327, mode: Int, status: DtcStatus): List<Dtc>? {
        var result = adapterLock.withLock { session.obd(mode, null, timeoutMs = Elm327.SLOW_TIMEOUT_MS) }
        if (!result.isSuccess && result.error !in ANSWERED_NOTHING) {
            result = adapterLock.withLock { session.obd(mode, null, timeoutMs = Elm327.SLOW_TIMEOUT_MS) }
        }
        // Having nothing to say is the normal, healthy answer. Not being heard is not.
        // For the main list only a plain "nothing" counts; the other two are optional and
        // older cars refuse them outright.
        val nothing = if (mode == 0x03) setOf(ObdError.NO_DATA) else ANSWERED_NOTHING
        if (!result.isSuccess) return if (result.error in nothing) emptyList() else null

        // Each message is decoded on its own rather than concatenating the bytes first:
        // every message carries its own padding, and on CAN its own leading count byte,
        // so merging the raw bytes would confuse the alignment detection.
        val messages = ObdParser.parseMessages(result.raw, mode)
        return when {
            messages.size > 1 -> messages
                .flatMap { Dtc.decodeList(it, status) }
                .distinctBy { it.code }
            else -> Dtc.decodeList(result.data, status)
        }
    }

    /**
     * Clears stored codes and turns the engine light off.
     *
     * Worth knowing what this actually does, because it is widely misunderstood: it
     * erases the stored and pending codes, the freeze frame, and resets every readiness
     * monitor to "not complete". It does not fix anything, and it does not clear
     * permanent codes. If the fault is still present the light comes back, usually within
     * a few dozen miles.
     */
    suspend fun clearDtcs(): ClearResult {
        val session = elm ?: return ClearResult(false, "Not connected to the car")

        // Snapshot the codes and freeze frame into the car's history first. Once mode 04
        // runs they are gone from the ECU for good, and the history is then the only
        // record that this fault ever happened — which is the difference between "a new
        // fault" and "the same fault for the fourth time".
        val erased = describeCodesToClear()

        return exclusive("Clearing codes") {
            val result = adapterLock.withLock {
                session.obd(0x04, null, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
            }
            if (!result.isSuccess && result.error != ObdError.NO_DATA) {
                if (result.error == ObdError.NOT_CONNECTED || result.error == ObdError.TIMEOUT) {
                    recordClear("Clear sent, result unknown", erased.second, happened = false)
                }
                return@exclusive ClearResult(false, "The car refused the clear request (${result.error}). Try again with the engine off and the ignition on.")
            }

            delay(500)
            val after = refreshDtcs()
            recordClear(
                if (after == null) "Clear sent, result unknown" else erased.first,
                erased.second,
                happened = after != null,
            )
            if (after != null) {
                _freezeFrame.value = null
                _monitorTests.value = emptyList()
            }
            refreshReadiness()

            if (after == null) {
                return@exclusive ClearResult(
                    false,
                    "The clear was sent, but the car didn't answer when checked. Read the codes " +
                        "again to see whether it worked.",
                )
            }
            val remaining = after.stored.size
            return@exclusive if (remaining == 0) {
                ClearResult(
                    true,
                    "Codes cleared. Readiness monitors have reset — the car needs a normal drive cycle " +
                        "before they'll be complete again, which matters if an emissions test is coming up.",
                )
            } else {
                ClearResult(
                    false,
                    "$remaining code${if (remaining == 1) "" else "s"} came straight back, which means the " +
                        "fault is still present rather than a leftover from an earlier repair.",
                )
            }
        }
    }

    data class ClearResult(val success: Boolean, val message: String)

    /**
     * Logs a fault-code event only when the set of codes has changed since last time.
     *
     * Reading codes three times in a row is one fact, not three, and a history padded
     * with duplicates is a history nobody reads.
     */
    private fun recordCodesIfChanged(snapshot: DtcSnapshot) {
        val vehicle = _currentVehicle.value ?: return
        val current = snapshot.all.map { it.code }.toSet()
        if (current == vehicle.lastCodes) return

        if (current.isNotEmpty()) {
            garage.record(
                vehicle.key,
                VehicleHistoryEvent(
                    timestamp = System.currentTimeMillis(),
                    type = EventType.CODES_FOUND,
                    title = "${current.size} fault code${if (current.size == 1) "" else "s"} present",
                    detail = snapshot.all.joinToString("\n") { dtc ->
                        "${dtc.code} — ${dtc.description}" +
                            (explain(dtc.code)?.let { " (expected: $it)" } ?: "")
                    },
                ),
            )
        }
        garage.updateLastCodes(vehicle.key, current)
        _currentVehicle.value = garage.vehicle(vehicle.key)
    }

    /** The codes and freeze frame about to be erased, as a title and detail for the history. */
    private fun describeCodesToClear(): Pair<String, String> {
        val snapshot = _dtcs.value
        val frame = _freezeFrame.value

        val detail = buildString {
            if (snapshot == null || snapshot.total == 0) {
                append("No codes were stored at the time of clearing.")
            } else {
                appendLine("Codes erased:")
                snapshot.all.forEach { appendLine("  ${it.code} — ${it.description}") }
            }
            if (frame != null && frame.values.isNotEmpty()) {
                appendLine()
                appendLine("Conditions when the fault was stored:")
                frame.values.forEach { (pid, readings) ->
                    readings.firstOrNull()?.let { reading ->
                        appendLine("  ${pid.name}: ${"%.1f".format(java.util.Locale.UK, reading.value)} ${reading.unit}".trimEnd())
                    }
                }
            }
        }.trim()

        val count = snapshot?.total ?: 0
        val title = if (count == 0) "Codes cleared (none stored)"
            else "$count code${if (count == 1) "" else "s"} cleared"
        return title to detail
    }

    /** Files a clear only once it is known what became of it. */
    private fun recordClear(title: String, detail: String, happened: Boolean) {
        file(EventType.CODES_CLEARED, title, detail)
        val vehicle = _currentVehicle.value ?: return
        if (!happened) return
        // The car now has no codes, so the next read is a genuinely new observation.
        garage.updateLastCodes(vehicle.key, emptySet())
        _currentVehicle.value = garage.vehicle(vehicle.key)
    }

    /** Ends a trip recording and files it, whichever button ended it. Null if none was running. */
    fun finishTrip(): java.io.File? {
        val stats = tripLogger.stats.value
        val saved = tripLogger.stop() ?: return null
        if (stats != null) {
            val uk = java.util.Locale.UK
            file(
                EventType.TRIP,
                "Trip recorded — %.1f km".format(uk, stats.distanceKm),
                buildString {
                    appendLine("Duration: ${stats.durationMs / 60000} min")
                    appendLine("Distance: %.1f km".format(uk, stats.distanceKm))
                    appendLine("Top speed: %.0f km/h".format(uk, stats.maxSpeed))
                    appendLine("Max RPM: %.0f".format(uk, stats.maxRpm))
                    appendLine("Max coolant: %.0f °C".format(uk, stats.maxCoolant))
                    append("Log file: ${saved.name}")
                },
            )
        }
        return saved
    }

    // ---------------------------------------------------------------------------------
    // Readiness, freeze frame, service 06
    // ---------------------------------------------------------------------------------

    suspend fun refreshReadiness(): Readiness? {
        val session = elm ?: return null
        return exclusive("Reading emissions monitors") {
            val readiness = readStatus(session)?.let { Readiness.decode(it) } ?: return@exclusive null
            _readiness.value = readiness
            return@exclusive readiness
        }
    }

    /**
     * Reads the freeze frame — the sensor snapshot the ECU saved when it stored a code.
     *
     * This is the single most useful thing for diagnosis, because it says what the engine
     * was doing at the moment the fault appeared: cold or hot, idling or at load, which
     * usually narrows the cause dramatically.
     */
    suspend fun refreshFreezeFrame(): FreezeFrame? {
        val session = elm ?: return null
        return exclusive("Reading freeze frame") {
            val trigger = adapterLock.withLock { session.obd(0x02, 0x02, expectedResponses = 1) }
            val triggerCode = if (trigger.isSuccess && trigger.data.size >= 3) {
                // Byte 0 is the frame number; the code itself is the two after it.
                Dtc.decodePair(trigger.data[1], trigger.data[2])
            } else if (trigger.isSuccess && trigger.data.size >= 2) {
                Dtc.decodePair(trigger.data[0], trigger.data[1])
            } else {
                null
            }

            val captured = mutableListOf<Pair<Pid, List<Reading>>>()
            for (pidId in FREEZE_FRAME_PIDS) {
                val definition = PidRegistry[pidId] ?: continue
                if (_supportedPids.value.isNotEmpty() && pidId !in _supportedPids.value) continue

                val result = adapterLock.withLock {
                    session.obd(0x02, pidId, expectedResponses = 1)
                }
                if (!result.isSuccess) continue

                // Mode 02 prefixes the payload with the frame number, so a response one
                // byte longer than the PID's own width has the frame number to strip.
                val payload = if (result.data.size == definition.bytes + 1) {
                    result.data.drop(1).toIntArray()
                } else {
                    result.data
                }
                if (payload.all { it == 0xFF } && pidId !in COUNTERS) continue
                val readings = definition.decode(payload)
                if (readings.isNotEmpty()) captured += definition to readings
            }

            if (triggerCode == null && captured.isEmpty()) {
                _freezeFrame.value = null
                return@exclusive null
            }

            val frame = FreezeFrame(triggerCode, captured)
            _freezeFrame.value = frame
            return@exclusive frame
        }
    }

    suspend fun refreshMonitorTests(): List<MonitorTest> {
        val session = elm ?: return emptyList()
        return exclusive("Reading on-board test results") {
            val collected = mutableListOf<MonitorTest>()

            // Ask which monitor IDs exist, then read each. Requesting 0x00 returns a
            // bitmap in the same shape as the PID support bitmaps.
            val available = mutableSetOf<Int>()
            for (base in listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0)) {
                val result = adapterLock.withLock {
                    session.obd(0x06, base, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
                }
                if (!result.isSuccess || result.data.size < 4) break
                available += ObdParser.decodeSupportedPids(result.data, base)
                if (result.data[3] and 0x01 == 0) break
            }

            for (mid in available.sorted().take(MAX_MONITOR_IDS)) {
                // echoesPid = false: service 06 repeats the monitor ID as the first byte
                // of every test record, so it is payload here, not an echo to discard.
                val result = adapterLock.withLock {
                    session.obd(0x06, mid, timeoutMs = Elm327.SLOW_TIMEOUT_MS, echoesPid = false)
                }
                if (!result.isSuccess) continue
                collected += Mode06.decode(result.data)
            }

            _monitorTests.value = collected
            return@exclusive collected
        }
    }

    // ---------------------------------------------------------------------------------
    // Vehicle identity
    // ---------------------------------------------------------------------------------

    /** True when the car couldn't be asked who it is, as opposed to having no answer. */
    @Volatile
    private var identityReadFailed = false

    suspend fun refreshVehicleInfo(): VehicleInfo? {
        val session = elm ?: return null
        return exclusive("Reading vehicle information") {
            var unheard = false
            // Asked twice if need be. These two decide which car's history this goes in.
            suspend fun identity(pid: Int): IntArray? {
                repeat(2) {
                    val result = adapterLock.withLock {
                        session.obd(0x09, pid, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
                    }
                    if (result.isSuccess) return result.data
                    if (result.error in ANSWERED_NOTHING) return null
                }
                unheard = true
                return null
            }
            val vin = identity(Mode09.PID_VIN)?.let { Mode09.parseVin(it) }
            val calibrations = identity(Mode09.PID_CALIBRATION_ID)
                ?.let { Mode09.parseCalibrationIds(it) }.orEmpty()
            identityReadFailed = vin == null && unheard

            val cvns = adapterLock.withLock {
                session.obd(0x09, Mode09.PID_CVN, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
            }.let { if (it.isSuccess) Mode09.parseCvns(it.data) else emptyList() }

            val ecuName = adapterLock.withLock {
                session.obd(0x09, Mode09.PID_ECU_NAME, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
            }.let { if (it.isSuccess) Mode09.parseEcuName(it.data) else null }

            val standard = adapterLock.withLock { session.obd(0x01, 0x1C) }
                .let { if (it.isSuccess && it.data.isNotEmpty()) PidRegistry.obdStandard(it.data[0]) else null }

            val fuel = adapterLock.withLock { session.obd(0x01, 0x51) }
                .let { if (it.isSuccess && it.data.isNotEmpty()) PidRegistry.fuelType(it.data[0]) else null }

            val voltage = runCatching {
                adapterLock.withLock { session.command("ATRV") }
                    .lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
            }.getOrNull()

            val info = VehicleInfo(
                vin = vin,
                calibrationIds = calibrations,
                calibrationVerificationNumbers = cvns,
                ecuName = ecuName,
                protocol = session.protocolDescription,
                adapter = session.adapterIdentity,
                batteryVoltage = voltage,
                obdStandard = standard,
                fuelType = fuel,
                supportedPids = _supportedPids.value,
            )
            if (elm !== session) return@exclusive null
            _vehicleInfo.value = info
            return@exclusive info
        }
    }

    // ---------------------------------------------------------------------------------
    // Terminal
    // ---------------------------------------------------------------------------------

    /** Sends an arbitrary command. Used by the terminal screen. */
    suspend fun sendRaw(command: String): String = withContext(Dispatchers.IO) {
        val session = elm ?: return@withContext "Not connected"
        // Anything that sets the adapter up differently has to be undone before the gauges
        // can use it again.
        val typed = command.filterNot { it.isWhitespace() }.uppercase()
        if (typed.startsWith("AT") && typed !in HARMLESS) settingsDisturbed = true
        try {
            adapterLock.withLock {
                session.command(command.trim().uppercase(), Elm327.SLOW_TIMEOUT_MS)
            }.trim()
        } catch (e: Exception) {
            e.message ?: "Command failed"
        }
    }

    private fun <T> MutableStateFlow<T>.update(transform: (T) -> T) {
        while (true) {
            val current = value
            if (compareAndSet(current, transform(current))) return
        }
    }

    companion object {
        private const val TAG = "ObdRepository"
        private const val HISTORY_POINTS = 120
        /**
         * Consecutive failures before a parameter is dropped from the rotation.
         *
         * Three was far too few. The older buses drop the occasional reply as a matter of
         * course, so three unlucky reads in a row is an ordinary event rather than
         * evidence of anything — and the consequence was a gauge going blank partway
         * through a drive and never coming back, because retirement only lifted on
         * reconnect. Twenty consecutive failures is a real signal; a handful is weather.
         */
        private const val MAX_PID_FAILURES = 20

        /**
         * How long a retired parameter stays retired before it is tried again.
         *
         * Retirement exists to stop bandwidth being wasted on a parameter the car claimed
         * to support and doesn't, which is worth avoiding on a link this slow. It should
         * not be a life sentence: a bus that was busy earlier may not be now.
         */
        private const val RETIRE_RETRY_MS = 60_000L

        /**
         * Consecutive full-scale readings before a parameter is treated as not implemented.
         *
         * Twenty, at roughly one read a second, is twenty seconds of an absolutely
         * unchanging maximum. A real sensor does not do that — even at sustained full
         * throttle the last digit moves.
         */
        private const val MAX_SATURATED_READS = 20

        /** Odometer, added to the standard in a later revision and rare before about 2018. */
        const val PID_ODOMETER = 0xA6
        const val PID_LOAD = 0x04
        const val PID_MAF = 0x10
        const val PID_RPM = 0x0C
        const val PID_THROTTLE = 0x11
        const val PID_SPEED = 0x0D
        const val PID_MAP = 0x0B
        const val PID_INTAKE_AIR = 0x0F

        /** An engine turning but not being driven. */
        const val MIN_RUNNING_RPM = 300.0
        const val IDLE_RPM_CEILING = 1_400.0

        /**
         * The load figure above which a stationary idling engine is not being described.
         *
         * Deliberately short of 100. An ECU padding with FF gives exactly 100.0, but a
         * diesel's genuine airflow ratio lands anywhere in the nineties, and both are
         * equally useless as a load reading.
         */
        const val IMPLAUSIBLE_LOAD_PERCENT = 92.0
        const val IMPLAUSIBLE_LOAD_READS = 6

        /** How often the engine management light is checked. One request each time. */
        private const val WARNING_CHECK_MS = 20_000L

        const val PID_VOLTAGE = 0x42
        private const val SUPPORT_ATTEMPTS = 3
        private const val MAX_UNFILED = 50
        private const val LOAD_INPUT_MAX_AGE_MS = 6_000L

        /** What the rules need to know to judge anything else: running, warm, moving. */
        private val CONTEXT_PIDS = listOf(PID_RPM, PID_SPEED, 0x05)

        /** Counters that stop at their maximum, where full scale is a real answer. */
        private val COUNTERS = setOf(0x1F, 0x21, 0x30, 0x31, 0x4D, 0x4E)

        private val TEMPERATURES = setOf(0x05, PID_INTAKE_AIR, 0x46, 0x5C)

        /** A gap this long between one-second checks means the phone slept, not the car. */
        private const val SLEPT_MS = 5_000L

        /** The car (or adapter) replied that there is nothing there, as against no reply. */
        private val ANSWERED_NOTHING = setOf(ObdError.NO_DATA, ObdError.BAD_RESPONSE, ObdError.UNKNOWN_COMMAND)

        private val HARMLESS = setOf("ATI", "ATRV", "ATDP", "ATDPN", "AT@1")

        /** An engine turning over in a car that isn't moving. */
        internal fun isParkedIdle(rpm: Double?, speed: Double?): Boolean =
            rpm != null && rpm in MIN_RUNNING_RPM..IDLE_RPM_CEILING && (speed == null || speed <= 0.0)

        /**
         * What a derived load figure is worked out from, best first.
         *
         * Airflow and engine speed give a real answer; throttle position alone gives a
         * shape. All three are polled when the estimate is in use, because which of them
         * the car will actually answer is not known until it has been asked.
         */
        private val LOAD_INPUTS = listOf(PID_MAF, PID_RPM, PID_MAP, PID_INTAKE_AIR, PID_THROTTLE)

        /**
         * Parameters that change over minutes rather than moments.
         *
         * Temperatures, fuel level and battery voltage. Reading these as often as engine
         * speed is bandwidth spent confirming that a number has not changed, on a link
         * where bandwidth is the entire constraint.
         */
        private val SLOW_MOVING = setOf(
            0x05, // coolant temperature
            0x0F, // intake air temperature
            0x2F, // fuel level
            0x42, // control module voltage
            0x46, // ambient air temperature
            0x5C, // oil temperature
            0x33, // barometric pressure
        )
        private const val POLL_YIELD_MS = 50L
        private const val MAX_MONITOR_IDS = 24

        /**
         * Backstop for opening the physical link, across every transport.
         *
         * Classic Bluetooth bounds its three attempts at 10 + 8 + 6 seconds plus settling,
         * so this sits above that total: it exists to catch a stall the transport didn't
         * anticipate, not to pre-empt the transport's own, more specific, diagnosis.
         */
        private const val OPEN_TIMEOUT_MS = 30_000L

        /**
         * The PIDs worth capturing from a freeze frame. Reading all of them would take
         * a minute on a slow adapter for very little extra diagnostic value.
         */
        val FREEZE_FRAME_PIDS = listOf(
            0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0D,
            0x0E, 0x0F, 0x10, 0x11, 0x1F, 0x2F, 0x42, 0x43, 0x46, 0x5C,
        )
    }
}
