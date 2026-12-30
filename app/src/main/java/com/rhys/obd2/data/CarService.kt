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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Progress and result of looking for every control unit in the car. */
data class ScanState(
    val running: Boolean = false,
    val step: String = "",
    val progress: Float = 0f,
    val modules: List<CarModule> = emptyList(),
    /** When it finished, or null while running or if it never got to the end. */
    val finishedAt: Long? = null,
    val problem: String? = null,
    /** False once something has been sent that can't be called back. */
    val canStop: Boolean = true,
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
            val restingVolts = BatteryTest.parseVolts(link.volts())
            requests.forEachIndexed { index, request ->
                if (index % PARKED_CHECK_EVERY == PARKED_CHECK_EVERY - 1) stillParked(link, restingVolts, found)
                // Never transmit on an identifier another unit has been heard replying on.
                if (found.any { it.response == request }) return@forEachIndexed
                _scan.value = _scan.value.copy(
                    step = "Looking for control units" + if (found.isEmpty()) "" else ", ${found.size} found",
                    progress = SEARCH_SHARE * index / requests.size,
                )
                try {
                    link.find(request)?.let { unit ->
                        // Two addresses reaching one unit is one unit.
                        if (found.none { it.response == unit.response }) found += unit
                    }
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
        // Restoring the adapter can't be interrupted, so a disconnect may have come and gone
        // meanwhile. These results would then belong to a car that isn't there any more.
        currentCoroutineContext().ensureActive()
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
        _scan.value = before.copy(running = true, step = "Clearing ${module.title}", problem = null, canStop = false)
        job = scope.launch {
            var sent = false
            var settled = false
            try {
                guarded({ problem -> _scan.value = before.copy(problem = if (sent) uncertain(module) else problem) }) {
                    borrow("Clearing ${module.title}") { session ->
                        requireParked(session)
                        val outcome = session.withModules { link ->
                            val now = recheck(link, module)
                            _scan.value = _scan.value.copy(modules = before.modules.replacing(now))
                            sent = true
                            val reply = attempt { link.ask(module.address, Uds.CLEAR_DTCS) }
                            delay(if (reply?.negativeCode == 0x78) STILL_WORKING_MS else CLEAR_SETTLE_MS)
                            Outcome(now, reply, withFaults(link, now))
                        }
                        currentCoroutineContext().ensureActive()
                        settled = true
                        report(before, outcome)
                    }
                }
            } finally {
                if (sent && !settled) {
                    record(EventType.CODES_CLEARED, "${module.title}: clear sent, result unknown", uncertain(module))
                }
            }
        }
    }

    private class Outcome(val erased: CarModule, val reply: Uds.Message?, val after: CarModule)

    private fun uncertain(module: CarModule) =
        "The connection was lost after ${module.title} was told to clear. It may or may not have done it. Scan again to find out."

    private fun List<CarModule>.replacing(module: CarModule) = map { if (it.address == module.address) module else it }

    /**
     * Looks again, immediately before erasing.
     *
     * The list on screen may be an hour old. This makes sure it is still the same unit, and
     * that anything stored since is written down before it is wiped.
     */
    private suspend fun recheck(link: Elm327.ModuleLink, module: CarModule): CarModule {
        val part = attempt { link.ask(module.address, "22%04X".format(Uds.DID_PART_NUMBER)) }
            ?.let { Uds.decodeText(it.data, Uds.DID_PART_NUMBER) }
        if (part != module.partNumber) {
            throw NotReady("${module.title} isn't answering the way it did when it was scanned, so nothing was cleared. Scan again.")
        }
        val now = withFaults(link, module)
        if (!now.faultsRead) throw NotReady("${module.title} wouldn't list its faults just now, so nothing was cleared.")
        return now
    }

    private fun report(before: ScanState, outcome: Outcome) {
        val module = outcome.erased
        val after = outcome.after
        val reply = outcome.reply
        val accepted = reply?.accepts(0x14) == true
        val cleared = after.faultsRead && after.faults.isEmpty()
        val problem = when {
            cleared && (accepted || reply?.negativeCode == 0x78) -> null
            reply == null || reply.negativeCode == 0x78 ->
                "${module.title} didn't confirm it, so the app can't tell whether it cleared. Scan again."
            !accepted -> "${module.title} refused. Some units only clear with the maker's own tool."
            !after.faultsRead -> "${module.title} accepted it, but wouldn't list its faults afterwards. Scan again to be sure."
            else -> "${after.faults.size} came straight back in ${module.title}, so the fault is still there."
        }
        if (accepted || cleared) {
            record(
                EventType.CODES_CLEARED,
                "${module.title}: faults cleared",
                "Erased:\n" + module.faults.joinToString("\n") { "  ${it.code} — ${it.description}" } +
                    (problem?.let { "\n\n$it" } ?: "\n\nNot retested yet."),
            )
        } else {
            record(EventType.NOTE, "${module.title}: clear not confirmed", problem.orEmpty())
        }
        val shown = if (after.faultsRead) after.copy(awaitingRetest = cleared) else module
        _scan.value = before.copy(modules = before.modules.replacing(shown), problem = problem)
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
        BatteryTest.parseVolts(session.command("ATRV"))?.let { volts ->
            if (volts < LOW_VOLTS) throw NotReady(
                "The battery is low (%.1f V). Charge it first: control units misbehave on a weak battery.".format(java.util.Locale.UK, volts),
            )
        }
        // Held for a few seconds, so a car that has only just stopped doesn't count.
        repeat(PARKED_READS) {
            checkParked(session)
            delay(PARKED_GAP_MS)
        }
    }

    /**
     * Whether the car has been started or driven since the scan began.
     *
     * The ordinary readings aren't available mid-scan, so the engine is asked by its own
     * address when it has one, and the voltage is watched for the alternator coming up.
     */
    private suspend fun stillParked(link: Elm327.ModuleLink, resting: Double?, found: List<ModuleAddress>) {
        if (isSimulated()) return
        val volts = BatteryTest.parseVolts(link.volts())
        val rising = volts != null && resting != null && volts > resting + 0.8 && volts > 13.0
        val engine = found.firstOrNull { it.request == 0x7E0 || (it.extended && (it.request shr 8) and 0xFF == 0x10) }
        val moving = engine != null && listOf("010C", "010D").any { question ->
            attempt { link.ask(engine, question) }?.takeIf { it.accepts(0x01) }?.data?.drop(2)?.any { it != 0 } == true
        }
        if (rising || moving) throw NotReady("The engine was started or the car moved, so the scan stopped. Park, engine off, and scan again.")
    }

    private suspend fun checkParked(session: Elm327) {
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
            // The highest answer from any unit. A gearbox reporting nothing doesn't mean the
            // engine isn't turning.
            session.obdFromEveryUnit(0x01, pid)?.let { replies ->
                return replies.maxOf { reply -> reply.fold(0) { a, b -> a * 256 + b } }
            }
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
        try {
            runBatteryTest(session, test)
        } finally {
            // The starter can pull the supply low enough to restart the adapter, which then
            // forgets how it was set up. Always put right, however the test ended.
            withContext(NonCancellable) { runCatching { session.initialise() } }
        }
        currentCoroutineContext().ensureActive()
        _battery.value = BatteryState(false, test.stage, _battery.value.volts, test.findings.toList())
        if (test.stage == BatteryTest.Stage.DONE) recordBattery(test.findings)
    }

    /**
     * The voltage never rose. Only the driver knows whether that's a dead alternator or an
     * engine that never caught, so they are asked rather than told.
     */
    fun answerDidItStart(started: Boolean) {
        val state = _battery.value
        if (state.stage != BatteryTest.Stage.DID_IT_START || state.volts == null) return
        val findings = if (started) state.findings + BatteryTest.notCharging(state.volts) else state.findings
        _battery.value = state.copy(stage = BatteryTest.Stage.DONE, findings = findings)
        recordBattery(findings)
    }

    private suspend fun runBatteryTest(session: Elm327, test: BatteryTest) {
        var lastGood = System.currentTimeMillis()
        while (test.stage in RUNNING_STAGES) {
            val raw = try {
                session.command("ATRV", VOLTS_TIMEOUT_MS)
            } catch (e: ObdTimeoutException) {
                ""
            }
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
    }

    private fun recordBattery(findings: List<BatteryTest.Finding>) {
        val worst = findings.maxOf { it.verdict }
        record(
            EventType.NOTE,
            "Battery test: ${worst.label.lowercase()}",
            findings.joinToString("\n") {
                "${it.name}: ${"%.1f".format(java.util.Locale.UK, it.volts)} V, ${it.verdict.label.lowercase()}. ${it.meaning}"
            },
        )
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
        const val STILL_WORKING_MS = 5_000L
        const val PARKED_CHECK_EVERY = 20
        const val PARKED_READS = 3
        const val PARKED_GAP_MS = 700L
        const val LOW_VOLTS = 11.8
        const val SAMPLE_MS = 100L
        const val VOLTS_TIMEOUT_MS = 1_500L
        const val SILENCE_MS = 12_000L
        val RUNNING_STAGES = setOf(
            BatteryTest.Stage.RESTING, BatteryTest.Stage.START_ENGINE, BatteryTest.Stage.CHARGING,
        )
    }
}
