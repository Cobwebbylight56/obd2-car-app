package com.rhys.obd2.data

import com.rhys.obd2.elm.Elm327
import com.rhys.obd2.elm.ModuleAccessException
import com.rhys.obd2.elm.ObdTimeoutException
import com.rhys.obd2.obd.CarModule
import com.rhys.obd2.obd.ModuleAddress
import com.rhys.obd2.obd.ModuleSearch
import com.rhys.obd2.obd.Uds
import com.rhys.obd2.transport.ObdConnectionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Progress and result of looking for every control unit in the car. */
data class ScanState(
    val running: Boolean = false,
    val step: String = "",
    val progress: Float = 0f,
    val modules: List<CarModule> = emptyList(),
    /** When it finished, or null while running or if it never got to the end. */
    val finishedAt: Long? = null,
    val problem: String? = null,
) {
    val faultCount: Int get() = modules.sumOf { it.faults.size }
}

data class BatteryState(
    val running: Boolean = false,
    val stage: BatteryTest.Stage = BatteryTest.Stage.RESTING,
    val volts: Double? = null,
    val findings: List<BatteryTest.Finding> = emptyList(),
    val problem: String? = null,
)

/**
 * The jobs that take the adapter over for a while, as opposed to reading a dial.
 *
 * Scanning every control unit, clearing one, and testing the battery. Each borrows the
 * adapter through [borrow], which holds everything else off until it is finished.
 */
class CarService(
    private val scope: CoroutineScope,
    /** Runs a block with sole use of the adapter. Null when nothing is connected. */
    private val borrow: suspend (label: String, block: suspend (Elm327) -> Unit) -> Boolean,
    private val isSimulated: () -> Boolean,
    private val record: (EventType, title: String, detail: String) -> Unit,
) {
    private val _scan = MutableStateFlow(ScanState())
    val scan: StateFlow<ScanState> = _scan.asStateFlow()

    private val _battery = MutableStateFlow(BatteryState())
    val battery: StateFlow<BatteryState> = _battery.asStateFlow()

    private var job: Job? = null

    /** Stops whatever is running and forgets the results, because the car has changed. */
    fun reset() {
        job?.cancel()
        job = null
        _scan.value = ScanState()
        _battery.value = BatteryState()
    }

    fun cancel() {
        job?.cancel()
        job = null
        _scan.value = _scan.value.let { if (it.running) it.copy(running = false, problem = "Stopped.") else it }
        _battery.value = _battery.value.let { if (it.running) BatteryState() else it }
    }

    // -----------------------------------------------------------------------------------
    // Control units
    // -----------------------------------------------------------------------------------

    fun startScan() {
        if (job?.isActive == true) return
        _scan.value = ScanState(running = true, step = "Checking the car is parked")
        job = scope.launch {
            guarded({ problem -> _scan.value = _scan.value.copy(running = false, problem = problem) }) {
                borrow("Checking control units") { session -> scanWith(session) }
            }
        }
    }

    private suspend fun scanWith(session: Elm327) {
        requireParked(session)
        val modules = session.withModules { link ->
            val found = mutableListOf<ModuleAddress>()
            val requests = if (link.extended) ModuleSearch.TWENTY_NINE_BIT else ModuleSearch.ELEVEN_BIT
            var silent = 0
            requests.forEachIndexed { index, request ->
                // Never transmit on an identifier another unit has been heard replying on.
                if (found.any { it.response == request }) return@forEachIndexed
                _scan.value = _scan.value.copy(
                    step = "Looking for control units" + if (found.isEmpty()) "" else ", ${found.size} found",
                    progress = SEARCH_SHARE * index / requests.size,
                )
                try {
                    link.find(request)?.let { found += it }
                    silent = 0
                } catch (e: ObdTimeoutException) {
                    if (++silent >= MAX_SILENT) throw e
                }
            }

            val modules = mutableListOf<CarModule>()
            found.forEachIndexed { index, address ->
                _scan.value = _scan.value.copy(
                    step = "Reading unit ${index + 1} of ${found.size}",
                    progress = SEARCH_SHARE + (1 - SEARCH_SHARE) * index / found.size,
                    modules = modules.toList(),
                )
                modules += describe(link, address)
            }
            _scan.value = _scan.value.copy(step = "Putting the adapter back", modules = modules, progress = 1f)
            modules
        }
        // Said only once the adapter is back to normal, because "finished" is when the
        // buttons start working again.
        recordScan(modules)
        _scan.value = ScanState(modules = modules, progress = 1f, finishedAt = System.currentTimeMillis())
    }

    private suspend fun describe(link: Elm327.ModuleLink, address: ModuleAddress): CarModule {
        suspend fun text(did: Int) = attempt { link.ask(address, "22%04X".format(did)) }
            ?.let { Uds.decodeText(it.data, did) }

        val base = CarModule(
            address = address,
            systemName = text(Uds.DID_SYSTEM_NAME),
            partNumber = text(Uds.DID_PART_NUMBER),
            software = text(Uds.DID_SOFTWARE),
        )
        return withFaults(link, base)
    }

    private suspend fun withFaults(link: Elm327.ModuleLink, module: CarModule): CarModule {
        val modern = attempt { link.ask(module.address, Uds.READ_DTCS) }
        if (modern?.accepts(0x19) == true) {
            return module.copy(faults = Uds.decodeDtcs(modern.data), faultsRead = true)
        }
        val older = attempt { link.ask(module.address, Uds.READ_DTCS_KWP) }
        if (older?.accepts(0x18) == true) {
            return module.copy(faults = Uds.decodeDtcsKwp(older.data), faultsRead = true)
        }
        return module.copy(faults = emptyList(), faultsRead = false)
    }

    /** One unit not answering one question must not end the whole scan. */
    private suspend fun attempt(block: suspend () -> Uds.Message?): Uds.Message? = try {
        block()
    } catch (e: ObdTimeoutException) {
        null
    }

    /**
     * Clears one control unit's faults, then reads them back.
     *
     * Sent once. If no answer comes back the app says it doesn't know, rather than trying
     * again or calling it done.
     */
    fun clear(module: CarModule) {
        if (job?.isActive == true || _scan.value.modules.none { it.address == module.address }) return
        val before = _scan.value
        _scan.value = before.copy(running = true, step = "Clearing ${module.title}", problem = null)
        job = scope.launch {
            guarded({ problem -> _scan.value = before.copy(problem = problem) }) {
                borrow("Clearing ${module.title}") { session ->
                    requireParked(session)
                    val (reply, after) = session.withModules { link ->
                        val reply = attempt { link.ask(module.address, Uds.CLEAR_DTCS) }
                        delay(CLEAR_SETTLE_MS)
                        reply to withFaults(link, module)
                    }
                    val accepted = reply?.accepts(0x14) == true
                    val problem = when {
                        reply == null -> "${module.title} didn't answer, so the app can't tell whether it cleared. Scan again."
                        !accepted -> "${module.title} refused. Some units only clear with the maker's own tool."
                        !after.faultsRead -> "${module.title} accepted it, but wouldn't list its faults afterwards. Scan again to be sure."
                        after.faults.isNotEmpty() ->
                            "${after.faults.size} came straight back in ${module.title}, so the fault is still there."
                        else -> null
                    }
                    if (accepted) {
                        record(
                            EventType.CODES_CLEARED,
                            "${module.title}: faults cleared",
                            "Erased:\n" + module.faults.joinToString("\n") { "  ${it.code} — ${it.description}" } +
                                (problem?.let { "\n\n$it" } ?: ""),
                        )
                    }
                    val shown = if (after.faultsRead) after else module
                    _scan.value = before.copy(
                        modules = before.modules.map { if (it.address == module.address) shown else it },
                        problem = problem,
                    )
                }
            }
        }
    }

    private fun recordScan(modules: List<CarModule>) {
        val faulty = modules.filter { it.faults.isNotEmpty() }
        val total = faulty.sumOf { it.faults.size }
        record(
            if (total > 0) EventType.CODES_FOUND else EventType.NOTE,
            if (total > 0) "Full scan: $total fault${plural(total)} in ${faulty.size} control unit${plural(faulty.size)}"
            else "Full scan: ${modules.size} control unit${plural(modules.size)}, no faults listed",
            modules.joinToString("\n") { module ->
                val list = when {
                    !module.faultsRead -> "wouldn't list its faults"
                    module.faults.isEmpty() -> "no faults"
                    else -> module.faults.joinToString("; ") { "${it.code} — ${it.description}" }
                }
                "${module.title}: $list"
            },
        )
    }

    /**
     * Stops unless the car itself says the engine is off and the wheels are still.
     *
     * Both have to be *read*. Not knowing the speed is not the same as being parked. Asked
     * again for every job, immediately before it, not when the screen was opened.
     */
    private suspend fun requireParked(session: Elm327) {
        if (isSimulated()) return
        val rpm = readNumber(session, 0x0C)
        val speed = readNumber(session, 0x0D)
        when {
            rpm == null || speed == null -> throw NotReady(
                "The car didn't confirm it's parked with the engine off. Turn the ignition on " +
                    "without starting the engine, then try again.",
            )
            speed > 0 -> throw NotReady("The car is moving. Park first.")
            rpm > 0 -> throw NotReady("Switch the engine off, leave the ignition on, then try again.")
        }
    }

    private suspend fun readNumber(session: Elm327, pid: Int): Int? {
        repeat(2) {
            val result = session.obd(0x01, pid)
            if (result.isSuccess && result.data.isNotEmpty()) return result.data.fold(0) { a, b -> a * 256 + b }
        }
        return null
    }

    // -----------------------------------------------------------------------------------
    // Battery
    // -----------------------------------------------------------------------------------

    fun startBatteryTest() {
        if (job?.isActive == true) return
        _battery.value = BatteryState(running = true)
        job = scope.launch {
            guarded({ problem -> _battery.value = _battery.value.copy(running = false, problem = problem) }) {
                borrow("Testing the battery") { session -> testBattery(session) }
            }
        }
    }

    private suspend fun testBattery(session: Elm327) {
        val test = BatteryTest(System.currentTimeMillis())
        var lastGood = System.currentTimeMillis()
        var disturbed = false
        while (test.stage in RUNNING_STAGES) {
            val raw = try {
                session.command("ATRV", VOLTS_TIMEOUT_MS)
            } catch (e: ObdTimeoutException) {
                ""
            }
            // Turning the starter can drop the socket's supply far enough to restart the
            // adapter. That is expected, and it just needs setting up again afterwards.
            if (raw.contains("ELM", ignoreCase = true) || raw.isEmpty()) disturbed = true
            val now = System.currentTimeMillis()
            val volts = BatteryTest.parseVolts(raw)
            if (volts != null) {
                lastGood = now
                test.onVoltage(volts, now)
                _battery.value = BatteryState(true, test.stage, volts, test.findings.toList())
            } else if (now - lastGood > SILENCE_MS) {
                throw NotReady("The adapter stopped reporting a voltage. Check it's fully pushed in and try again.")
            }
            delay(SAMPLE_MS)
        }
        if (disturbed) session.initialise()

        _battery.value = BatteryState(false, test.stage, _battery.value.volts, test.findings.toList())
        if (test.stage == BatteryTest.Stage.DONE) {
            val worst = test.findings.maxOf { it.verdict }
            record(
                EventType.NOTE,
                "Battery test: ${worst.label.lowercase()}",
                test.findings.joinToString("\n") {
                    "${it.name}: %.1f V, ${it.verdict.label.lowercase()}. ${it.meaning}".format(java.util.Locale.UK, it.volts)
                },
            )
        }
    }

    // -----------------------------------------------------------------------------------

    /** Turns everything that can go wrong into something to read, and never a crash. */
    private suspend fun guarded(fail: (String) -> Unit, block: suspend () -> Boolean) {
        try {
            if (!block()) fail("Not connected to the car.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotReady) {
            fail(e.message.orEmpty())
        } catch (e: ModuleAccessException) {
            fail(e.message.orEmpty())
        } catch (e: ObdTimeoutException) {
            fail("The adapter stopped answering. Nothing was changed by looking; try again.")
        } catch (e: ObdConnectionException) {
            fail("The connection to the adapter dropped.")
        }
    }

    private class NotReady(message: String) : Exception(message)

    private fun plural(n: Int) = if (n == 1) "" else "s"

    private companion object {
        const val SEARCH_SHARE = 0.7f
        const val MAX_SILENT = 3
        const val CLEAR_SETTLE_MS = 1_000L
        const val SAMPLE_MS = 100L
        const val VOLTS_TIMEOUT_MS = 1_500L
        const val SILENCE_MS = 12_000L
        val RUNNING_STAGES = setOf(
            BatteryTest.Stage.RESTING, BatteryTest.Stage.START_ENGINE, BatteryTest.Stage.CHARGING,
        )
    }
}
