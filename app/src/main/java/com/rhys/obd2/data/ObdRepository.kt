package com.rhys.obd2.data

import android.content.Context
import android.util.Log
import com.rhys.obd2.elm.Elm327
import com.rhys.obd2.obd.MonitorTest
import com.rhys.obd2.obd.PidRegistry
import com.rhys.obd2.obd.Readiness
import com.rhys.obd2.obd.Reading
import com.rhys.obd2.obd.VehicleInfo
import com.rhys.obd2.transport.AdapterDevice
import com.rhys.obd2.transport.AdapterKind
import com.rhys.obd2.transport.BleTransport
import com.rhys.obd2.transport.ClassicBtTransport
import com.rhys.obd2.transport.DemoTransport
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps the car connected, and is the one way in for the rest of the app.
 *
 * Deliberately a single object rather than one per screen: the adapter is a single
 * half-duplex resource, so having one place that serialises access to it is what keeps
 * the dashboard polling from colliding with a code read.
 *
 * What it doesn't do itself: [AdapterAccess] decides whose turn it is, [CarReadings] judges
 * what comes back, [CarRecords] reads fault codes and the car's identity, and [CurrentCar]
 * knows whose history to write in.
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

    /** The adapter in use, so recovery reopens this one and not merely the last one saved. */
    @Volatile
    private var device: AdapterDevice? = null

    /** A connection still being made, so that giving up on it can close it. */
    @Volatile
    private var opening: ObdTransport? = null

    /** Goes up whenever the connection is dropped or replaced, so a late one knows it is late. */
    private val generation = AtomicInteger(0)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    /** Requests per second actually achieved, which varies hugely between adapters. */
    private val _pollRate = MutableStateFlow(0.0)
    val pollRate: StateFlow<Double> = _pollRate.asStateFlow()

    val tripLogger = TripLogger(context)
    val garage = Garage(context)

    private val adapter = AdapterAccess()
    private val car = CurrentCar(garage, isExpected = { device != null })
    private val records = CarRecords(adapter, garage, car)
    private val readings = CarReadings(records.supportedPids, garage, car, tripLogger)

    val busy: StateFlow<String?> = adapter.busy
    val currentVehicle: StateFlow<Vehicle?> = car.vehicle

    val liveData: StateFlow<Map<Int, LiveValue>> = readings.liveData
    val findings: StateFlow<List<Abnormality>> = readings.findings
    val checkedCount: StateFlow<Int> = readings.checkedCount
    val loadEstimate: StateFlow<LoadEstimator.Estimate?> = readings.loadEstimate
    val loadUnusableReason: StateFlow<String?> = readings.loadUnusableReason

    val supportedPids: StateFlow<Set<Int>> = records.supportedPids
    val vehicleInfo: StateFlow<VehicleInfo?> = records.vehicleInfo
    val dtcs: StateFlow<DtcSnapshot?> = records.dtcs
    val codeReadFailed: StateFlow<Boolean> = records.codeReadFailed
    val readiness: StateFlow<Readiness?> = records.readiness
    val freezeFrame: StateFlow<FreezeFrame?> = records.freezeFrame
    val monitorTests: StateFlow<List<MonitorTest>> = records.monitorTests

    suspend fun refreshDtcs(): DtcSnapshot? = records.refreshDtcs()
    suspend fun clearDtcs(): CarRecords.ClearResult = records.clearDtcs()
    suspend fun refreshReadiness(): Readiness? = records.refreshReadiness()
    suspend fun refreshFreezeFrame(): FreezeFrame? = records.refreshFreezeFrame()
    suspend fun refreshMonitorTests(): List<MonitorTest> = records.refreshMonitorTests()
    suspend fun refreshVehicleInfo(): VehicleInfo? = records.refreshVehicleInfo()

    /** Which declared part accounts for a fault code, in words, or null when none does. */
    fun explain(code: String): String? = car.explain(code)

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

    /** Jobs that borrow the adapter: control unit scans, battery test. */
    val service = CarService(
        scope = scope,
        borrow = { label, block ->
            val session = adapter.elm
            // Not while reconnecting either: until the car has been identified again, the
            // results on screen may belong to a different one.
            if (session == null || !adapter.isConnected || recovering.get()) false else {
                adapter.exclusive(label) { adapter.turn { block(session) } }
                true
            }
        },
        isSimulated = { adapter.transport is DemoTransport },
        record = { type, title, detail -> car.file(type, title, detail) },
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
            adapter.turn { session.initialise(onStep) }.also {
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
        adapter.publish(newTransport, session)
        opening = null
        settings.lastDevice = Settings.SavedDevice(device.name, device.address, device.kind)

        if (!init.success) {
            // The adapter is alive but the car isn't answering. Stay connected: the user
            // can still use the terminal, and turning the ignition on may be all it needs.
            report(ConnectionState.Failed(init.message ?: "Couldn't talk to the vehicle", device.name))
            return false
        }

        report(ConnectionState.Connected(device.name, device.kind, init.adapter, init.protocol))
        records.noteAdapter(init)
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
        records.discoverSupportedPids()
        // Identifying needs the VIN, so this waits for the service 09 read rather
        // than racing it — a car filed under "unidentified" and then again under its
        // VIN would split its own history in two.
        refreshVehicleInfo()
        car.become(identify(device))
        // The diagnostic rules cannot judge this car until they know what has been
        // changed on it, and that is only knowable once the car has been identified.
        applyModifications()
        car.fileWaiting()
    }

    /**
     * Which car this is.
     *
     * When the car's identity couldn't be *read* (as opposed to the car having none), the
     * car last seen on this adapter is a far better guess than a new one.
     */
    private fun identify(device: AdapterDevice): Vehicle {
        if (records.identityReadFailed) {
            settings.lastCarFor(device.address)?.let { garage.vehicle(it) }?.let { return it }
        }
        return garage.identify(records.vehicleInfo.value, device.address).also {
            if (!records.identityReadFailed) settings.rememberCar(device.address, it.key)
        }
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
        adapter.close()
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
        readings.forget()
        records.forget()
        car.forget()
        lastWarningState = null
        lastWarningCheck = 0L
        _warnings.value = null
    }

    val isConnected: Boolean
        get() = adapter.isConnected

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
            val session = adapter.elm
            val live = pace == Pace.LIVE || tripLogger.isLogging.value
            if (session == null || !adapter.isConnected || pace == Pace.PAUSED ||
                recovering.get() || adapter.isWanted
            ) {
                _pollRate.value = 0.0
                delay(POLL_YIELD_MS)
                continue
            }

            // One bad pass must not end monitoring for the rest of the drive.
            try {
                if (settingsDisturbed) {
                    settingsDisturbed = false
                    adapter.turn { session.initialise() }
                }
                readings.giveRetiredAnotherChance()
                for (pid in thisPass(pass, live)) {
                    // Hand over at once when something else needs the adapter.
                    if (adapter.isWanted || recovering.get()) break
                    readAndStore(session, pid)
                    samples++
                }
                // Answered by the adapter itself, so it costs the car's network nothing.
                // On the passes that also ask for engine speed, which decides what it means.
                if (!live || pass % 4 == 2) {
                    runCatching { adapter.turn { session.command("ATRV") } }.getOrNull()
                        ?.let { readings.acceptVoltage(it) }
                }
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
        val shown = if (live) readings.withLoadInputs(pollTargets) else emptyList()
        val onScreen = shown.filter { readings.isUsable(it) && (it !in SLOW_MOVING || pass % 4 == 0) }
        val context = if (!live || pass % 4 == 2) CONTEXT_PIDS.filter { readings.isUsable(it) && it !in shown } else emptyList()
        // Engine speed is always asked for, supported or not: it is how the app knows
        // whether the car is there at all.
        val heartbeat = if (onScreen.isEmpty() && context.isEmpty()) listOf(CarReadings.PID_RPM) else emptyList()
        return (onScreen + context + listOfNotNull(nextWatched(pass, live, shown)) + heartbeat).distinct()
    }

    private suspend fun readAndStore(session: Elm327, pidId: Int) {
        if (PidRegistry[pidId] == null) return
        val result = adapter.turn { session.obd(0x01, pidId, expectedResponses = 1) }
        // Something came back, so the link is alive whatever the value turns out to be.
        if (result.isSuccess) lastGoodRead = System.currentTimeMillis()
        readings.accept(pidId, result)
    }

    private fun nextWatched(pass: Int, live: Boolean, shown: List<Int>): Int? {
        // Before the car has said what it has, asking for things it may not have only slows
        // down the gauges somebody is looking at.
        if (records.supportedPids.value.isEmpty() || (live && pass % 4 != 1)) return null
        val watched = AbnormalReadingMonitor.RULED.filter {
            PidRegistry.isPollable(it) && readings.isUsable(it) && it !in shown && it !in CONTEXT_PIDS
        }
        return watched.getOrNull(watchIndex++ % watched.size.coerceAtLeast(1))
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

            val connected = adapter.isConnected
            if (connected && (adapter.isWanted || pace == Pace.PAUSED)) {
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
        car.file(EventType.COMMS, "Connection interrupted", reason)

        if (adapter.isConnected) {
            _link.value = LinkState.Recovering(1, "Asking the car again")
            if (carAnswers()) return recovered("Answered when asked again.")
            _link.value = LinkState.Recovering(2, "Reselecting the car's protocol")
            if (adapter.elm?.let { adapter.turn { it.reselectProtocol() } } == true) {
                return recovered("Answered after reselecting the protocol.")
            }
        }

        var attempt = 3
        var wait = timing.firstRetryMs
        while (System.currentTimeMillis() - startedAt < timing.giveUpAfterMs) {
            _link.value = LinkState.Recovering(attempt, "Reopening the connection")
            adapter.close()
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

        adapter.close()
        _link.value = LinkState.Lost(reason)
        car.file(
            EventType.COMMS, "Connection lost",
            "Kept trying for ${timing.giveUpAfterMs / 60_000} minutes. Tap Reconnect when you're back at the car.",
        )
    }

    private suspend fun carAnswers(): Boolean {
        val session = adapter.elm ?: return false
        return adapter.turn { session.obd(0x01, CarReadings.PID_RPM, expectedResponses = 1) }.isSuccess
    }

    private suspend fun recovered(how: String) {
        readings.forgiveSilence()
        lastGoodRead = System.currentTimeMillis()
        lastWarningCheck = 0L
        _link.value = LinkState.Live
        car.file(EventType.COMMS, "Connection restored", how)
        if (records.supportedPids.value.isEmpty()) records.discoverSupportedPids()
    }

    /**
     * After reopening, checks it is still the same car.
     *
     * The same adapter can be moved to another one while the app is looking for the first,
     * and carrying on would file one car's faults under the other.
     */
    private suspend fun confirmSameCar(target: AdapterDevice) {
        val before = car.vehicle.value ?: return learnTheCar(target)
        val info = refreshVehicleInfo()
        // Only a different answer means a different car. Not getting one, or getting less of
        // one than before, is an ordinary thing for a car that has only just woken up.
        val calibration = info?.calibrationIds?.firstOrNull { it.isNotBlank() }
        val different = when {
            info == null || records.identityReadFailed -> false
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
        val key = car.vehicle.value?.key ?: return
        garage.vehicle(key)?.let { car.become(it) }
        readings.setModifications(garage.modificationsFor(key))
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

        val status = records.readStatus(session) ?: return
        lastGoodRead = System.currentTimeMillis()
        readings.noteFuel(status, records.vehicleInfo.value?.fuelType)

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

    private fun recordWarning(title: String, detail: String) = car.file(EventType.WARNING, title, detail)

    // ---------------------------------------------------------------------------------
    // Trips
    // ---------------------------------------------------------------------------------

    /** Ends a trip recording and files it, whichever button ended it. Null if none was running. */
    fun finishTrip(): java.io.File? {
        val stats = tripLogger.stats.value
        val saved = tripLogger.stop() ?: return null
        if (stats != null) {
            val uk = java.util.Locale.UK
            car.file(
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
    // Terminal
    // ---------------------------------------------------------------------------------

    /** Sends an arbitrary command. Used by the terminal screen. */
    suspend fun sendRaw(command: String): String = withContext(Dispatchers.IO) {
        val session = adapter.elm ?: return@withContext "Not connected"
        // Anything that sets the adapter up differently has to be undone before the gauges
        // can use it again.
        val typed = command.filterNot { it.isWhitespace() }.uppercase()
        if (typed.startsWith("AT") && typed !in HARMLESS) settingsDisturbed = true
        try {
            adapter.turn {
                session.command(command.trim().uppercase(), Elm327.SLOW_TIMEOUT_MS)
            }.trim()
        } catch (e: Exception) {
            e.message ?: "Command failed"
        }
    }

    companion object {
        private const val TAG = "ObdRepository"

        /** How often the engine management light is checked. One request each time. */
        private const val WARNING_CHECK_MS = 20_000L

        private const val MAX_UNFILED = 50

        /** What the rules need to know to judge anything else: running, warm, moving. */
        private val CONTEXT_PIDS = listOf(CarReadings.PID_RPM, CarReadings.PID_SPEED, 0x05)

        /** A gap this long between one-second checks means the phone slept, not the car. */
        private const val SLEPT_MS = 5_000L

        private val HARMLESS = setOf("ATI", "ATRV", "ATDP", "ATDPN", "AT@1")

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

        /**
         * Backstop for opening the physical link, across every transport.
         *
         * Classic Bluetooth bounds its three attempts at 10 + 8 + 6 seconds plus settling,
         * so this sits above that total: it exists to catch a stall the transport didn't
         * anticipate, not to pre-empt the transport's own, more specific, diagnosis.
         */
        private const val OPEN_TIMEOUT_MS = 30_000L
    }
}
