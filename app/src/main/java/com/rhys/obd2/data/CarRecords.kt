package com.rhys.obd2.data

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the car has written down: its fault codes, its self-tests, and who it is.
 *
 * Read when asked for, unlike the gauges. Each read has the adapter to itself, and each
 * tells "the car says there is nothing" apart from "the car didn't answer".
 */
class CarRecords(
    private val adapter: AdapterAccess,
    private val garage: Garage,
    private val car: CurrentCar,
) {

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

    /** Set when the last attempt to read fault codes failed, which is not "no faults". */
    private val _codeReadFailed = MutableStateFlow(false)
    val codeReadFailed: StateFlow<Boolean> = _codeReadFailed.asStateFlow()

    /** True when the car couldn't be asked who it is, as opposed to having no answer. */
    @Volatile
    var identityReadFailed = false
        private set

    /** What the adapter said about itself while connecting. */
    fun noteAdapter(init: Elm327.InitResult) {
        _vehicleInfo.value = (_vehicleInfo.value ?: VehicleInfo()).copy(
            protocol = init.protocol,
            adapter = init.adapter,
            batteryVoltage = init.batteryVoltage,
        )
    }

    /** Clears all of it, because it belongs to a car that is no longer there. */
    fun forget() {
        _supportedPids.value = emptySet()
        _vehicleInfo.value = null
        _dtcs.value = null
        _codeReadFailed.value = false
        _freezeFrame.value = null
        _readiness.value = null
        _monitorTests.value = emptyList()
    }

    // ---------------------------------------------------------------------------------
    // What this car can report
    // ---------------------------------------------------------------------------------

    /**
     * Walks the support bitmaps to learn which PIDs this car implements.
     *
     * Each bitmap's last bit says whether the next block exists, so the walk stops as
     * soon as a car says it has no more — asking anyway just wastes time on slow adapters.
     */
    suspend fun discoverSupportedPids() {
        val session = adapter.elm ?: return
        val supported = mutableSetOf<Int>()

        adapter.exclusive("Checking what this car supports") {
            for (base in PidRegistry.SUPPORT_PIDS) {
                // Every unit's list, joined. Taking one unit's marked the engine's own
                // readings "not reported" whenever a smaller unit answered as well.
                var replies: List<IntArray>? = null
                for (attempt in 0 until SUPPORT_ATTEMPTS) {
                    replies = adapter.turn { session.obdFromEveryUnit(0x01, base) }
                        ?.filter { it.size >= 4 }?.ifEmpty { null }
                    if (replies != null) break
                }
                if (replies == null) break
                replies.forEach { supported += ObdParser.decodeSupportedPids(it, base) }
                // Bit 0 of the last byte means "the next block of 32 PIDs is described too".
                if (replies.none { it[3] and 0x01 != 0 }) break
            }
        }

        if (adapter.elm !== session) return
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

    /** Service 01 PID 01 from every unit that answers, joined into one. */
    suspend fun readStatus(session: Elm327): IntArray? =
        adapter.turn { session.obdFromEveryUnit(0x01, 0x01) }?.let { Readiness.combine(it) }

    // ---------------------------------------------------------------------------------
    // Fault codes
    // ---------------------------------------------------------------------------------

    suspend fun refreshDtcs(): DtcSnapshot? {
        val session = adapter.elm
        if (session == null) {
            _codeReadFailed.value = car.isExpected()
            return null
        }
        return adapter.exclusive("Reading fault codes") {
            // Services 03, 07 and 0A are three different lists, and a car can have codes
            // in one but not the others. Reading only 03 is why some scanners miss faults.
            val listed = readDtcList(session, 0x03, DtcStatus.STORED)
            val status = readStatus(session)
            // The connection was changed meanwhile, so this is about a car that isn't here.
            if (adapter.elm !== session) return@exclusive null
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

            if (adapter.elm !== session) return@exclusive null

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
        var result = adapter.turn { session.obd(mode, null, timeoutMs = Elm327.SLOW_TIMEOUT_MS) }
        if (!result.isSuccess && result.error !in ANSWERED_NOTHING) {
            result = adapter.turn { session.obd(mode, null, timeoutMs = Elm327.SLOW_TIMEOUT_MS) }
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
        val session = adapter.elm ?: return ClearResult(false, "Not connected to the car")

        // Snapshot the codes and freeze frame into the car's history first. Once mode 04
        // runs they are gone from the ECU for good, and the history is then the only
        // record that this fault ever happened — which is the difference between "a new
        // fault" and "the same fault for the fourth time".
        val erased = describeCodesToClear()

        return adapter.exclusive("Clearing codes") {
            val result = adapter.turn {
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
        val vehicle = car.vehicle.value ?: return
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
                            (car.explain(dtc.code)?.let { " (expected: $it)" } ?: "")
                    },
                ),
            )
        }
        garage.updateLastCodes(vehicle.key, current)
        car.reload(vehicle.key)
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
        car.file(EventType.CODES_CLEARED, title, detail)
        val vehicle = car.vehicle.value ?: return
        if (!happened) return
        // The car now has no codes, so the next read is a genuinely new observation.
        garage.updateLastCodes(vehicle.key, emptySet())
        car.reload(vehicle.key)
    }

    // ---------------------------------------------------------------------------------
    // Self-tests and freeze frame
    // ---------------------------------------------------------------------------------

    suspend fun refreshReadiness(): Readiness? {
        val session = adapter.elm ?: return null
        return adapter.exclusive("Reading emissions monitors") {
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
        val session = adapter.elm ?: return null
        return adapter.exclusive("Reading freeze frame") {
            val trigger = adapter.turn { session.obd(0x02, 0x02, expectedResponses = 1) }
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

                val result = adapter.turn {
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
                if (payload.all { it == 0xFF } && pidId !in CarReadings.COUNTERS) continue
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
        val session = adapter.elm ?: return emptyList()
        return adapter.exclusive("Reading on-board test results") {
            val collected = mutableListOf<MonitorTest>()

            // Ask which monitor IDs exist, then read each. Requesting 0x00 returns a
            // bitmap in the same shape as the PID support bitmaps.
            val available = mutableSetOf<Int>()
            for (base in listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0)) {
                val result = adapter.turn {
                    session.obd(0x06, base, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
                }
                if (!result.isSuccess || result.data.size < 4) break
                available += ObdParser.decodeSupportedPids(result.data, base)
                if (result.data[3] and 0x01 == 0) break
            }

            for (mid in available.sorted().take(MAX_MONITOR_IDS)) {
                // echoesPid = false: service 06 repeats the monitor ID as the first byte
                // of every test record, so it is payload here, not an echo to discard.
                val result = adapter.turn {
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
    // Who the car is
    // ---------------------------------------------------------------------------------

    suspend fun refreshVehicleInfo(): VehicleInfo? {
        val session = adapter.elm ?: return null
        return adapter.exclusive("Reading vehicle information") {
            var unheard = false
            // Asked twice if need be. These two decide which car's history this goes in.
            suspend fun identity(pid: Int): IntArray? {
                repeat(2) {
                    val result = adapter.turn {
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

            val cvns = adapter.turn {
                session.obd(0x09, Mode09.PID_CVN, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
            }.let { if (it.isSuccess) Mode09.parseCvns(it.data) else emptyList() }

            val ecuName = adapter.turn {
                session.obd(0x09, Mode09.PID_ECU_NAME, timeoutMs = Elm327.SLOW_TIMEOUT_MS)
            }.let { if (it.isSuccess) Mode09.parseEcuName(it.data) else null }

            val standard = adapter.turn { session.obd(0x01, 0x1C) }
                .let { if (it.isSuccess && it.data.isNotEmpty()) PidRegistry.obdStandard(it.data[0]) else null }

            val fuel = adapter.turn { session.obd(0x01, 0x51) }
                .let { if (it.isSuccess && it.data.isNotEmpty()) PidRegistry.fuelType(it.data[0]) else null }

            val voltage = runCatching {
                adapter.turn { session.command("ATRV") }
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
            if (adapter.elm !== session) return@exclusive null
            _vehicleInfo.value = info
            return@exclusive info
        }
    }

    private companion object {
        const val TAG = "CarRecords"
        const val SUPPORT_ATTEMPTS = 3
        const val MAX_MONITOR_IDS = 24

        /** The car (or adapter) replied that there is nothing there, as against no reply. */
        val ANSWERED_NOTHING = setOf(ObdError.NO_DATA, ObdError.BAD_RESPONSE, ObdError.UNKNOWN_COMMAND)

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
