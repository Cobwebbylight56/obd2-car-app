package com.rhys.obd2.data

import android.util.Log
import com.rhys.obd2.elm.ObdError
import com.rhys.obd2.elm.ObdParser
import com.rhys.obd2.elm.ObdResult
import com.rhys.obd2.obd.Pid
import com.rhys.obd2.obd.PidRegistry
import com.rhys.obd2.obd.Reading
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Makes sense of what the car sends back.
 *
 * Whether to believe a reading, whether it is out of range, what to show when the car's own
 * figure is no use, and what is worth writing in its history. Never talks to the car: it is
 * handed answers, which is what lets it be tested without one.
 */
class CarReadings(
    /** What this car says it can report. Empty until it has been asked. */
    private val supported: StateFlow<Set<Int>>,
    private val garage: Garage,
    private val car: CurrentCar,
    private val tripLogger: TripLogger,
) {

    private val _liveData = MutableStateFlow<Map<Int, LiveValue>>(emptyMap())
    val liveData: StateFlow<Map<Int, LiveValue>> = _liveData.asStateFlow()

    private val abnormalMonitor = AbnormalReadingMonitor()

    /** Everything currently reading wrongly, plus what has recovered, for the Health screen. */
    private val _findings = MutableStateFlow<List<Abnormality>>(emptyList())
    val findings: StateFlow<List<Abnormality>> = _findings.asStateFlow()

    /** How many readings have been checked, so "nothing unusual" can say out of how many. */
    private val _checkedCount = MutableStateFlow(0)
    val checkedCount: StateFlow<Int> = _checkedCount.asStateFlow()

    private val loadEstimator = LoadEstimator()

    /** The estimate's confidence and inputs, for the tile to state alongside the number. */
    private val _loadEstimate = MutableStateFlow<LoadEstimator.Estimate?>(null)
    val loadEstimate: StateFlow<LoadEstimator.Estimate?> = _loadEstimate.asStateFlow()

    /** Cleared on each connection, so one reading is kept per session. */
    private var odometerRecorded = false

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

    /** Clears all of it, because it belongs to a car that is no longer there. */
    fun forget() {
        forgiveSilence()
        unsupportedPids.clear()
        saturatedCounts.clear()
        seenReal.clear()
        odometerRecorded = false
        loadEstimator.reset()
        _loadEstimate.value = null
        implausibleLoadReads = 0
        _loadUnusableReason.value = null
        abnormalMonitor.reset()
        _findings.value = emptyList()
        _checkedCount.value = 0
        _liveData.value = emptyMap()
    }

    /** Readings that were given up on may only have failed because the link was failing. */
    fun forgiveSilence() {
        deadPids.clear()
        retiredAt.clear()
        failureCounts.clear()
    }

    /** Whether it is worth asking for [pidId] at the moment. */
    fun isUsable(pidId: Int): Boolean {
        val known = supported.value
        return pidId !in deadPids && pidId !in unsupportedPids && (known.isEmpty() || pidId in known)
    }

    /** Applies the owner's list of changed parts, including to anything already flagged. */
    fun setModifications(modifications: VehicleModifications) {
        abnormalMonitor.setModifications(modifications)
        _findings.value = abnormalMonitor.findings
    }

    /** Give retired parameters another go periodically, rather than writing them off. */
    fun giveRetiredAnotherChance() {
        val now = System.currentTimeMillis()
        retiredAt.entries.filter { now - it.value >= RETIRE_RETRY_MS }.forEach {
            deadPids -= it.key
            failureCounts.remove(it.key)
            retiredAt.remove(it.key)
        }
    }

    /**
     * Works out whether this is a diesel, when the car gives enough to be sure.
     *
     * The flag for "diesel" was only added to the standard later, so on an older car its
     * absence proves nothing. Fuel trims do: only a petrol engine has them. When neither
     * settles it, the rules that depend on it stay quiet.
     */
    fun noteFuel(status: IntArray, reportedFuel: String?) {
        val fuel = reportedFuel.orEmpty()
        when {
            status.getOrElse(1) { 0 } and 0x08 != 0 || fuel.contains("diesel", ignoreCase = true) ->
                abnormalMonitor.setDiesel(true)
            0x06 in supported.value -> abnormalMonitor.setDiesel(false)
        }
    }

    // ---------------------------------------------------------------------------------
    // Taking a reading
    // ---------------------------------------------------------------------------------

    /** Takes one answer from the car, or the lack of one. */
    fun accept(pidId: Int, result: ObdResult) {
        val definition = PidRegistry[pidId] ?: return
        if (!result.isSuccess) {
            wentUnanswered(pidId, definition, result.error)
            return
        }
        failureCounts.remove(pidId)
        if (!isBelievable(pidId, definition, result.data)) return
        val readings = decode(pidId, definition, result)
        if (readings.isEmpty()) return

        // The odometer is worth keeping outside the car, because the car keeps no history
        // of it — only the current number. Recorded once a session rather than on every
        // read, since it changes by a tenth of a kilometre at a time and a log of that
        // would be noise.
        if (pidId == PID_ODOMETER && !odometerRecorded) {
            readings.firstOrNull()?.value?.takeIf { it > 0 }?.let { km ->
                car.vehicle.value?.let { vehicle ->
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

    private fun wentUnanswered(pidId: Int, definition: Pid, error: ObdError?) {
        // Without it nobody knows whether the engine is running, and guessing is what
        // turned an ordinary key-off into a dead alternator.
        if (pidId == PID_RPM) abnormalMonitor.engineUnknown()
        if (error == ObdError.NOT_CONNECTED) return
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
    }

    /** False when the car sent padding, not a reading. */
    private fun isBelievable(pidId: Int, definition: Pid, data: IntArray): Boolean {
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
        val padding = data.isNotEmpty() && data.all { it == 0xFF } && pidId !in COUNTERS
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
                return false
            }
            // Never yet anything but full scale, so there is no reason to believe this one.
            // Judging it anyway put a 215 °C oil temperature in a car's permanent history.
            // Nor for a temperature, ever: full scale there is a couple of hundred degrees.
            return pidId in seenReal && pidId !in TEMPERATURES
        }
        saturatedCounts.remove(pidId)
        seenReal += pidId
        return true
    }

    private fun decode(pidId: Int, definition: Pid, result: ObdResult): List<Reading> {
        // More than one unit can report these, and the gearbox's zero isn't the engine's speed.
        val data = if (pidId == PID_RPM || pidId == PID_SPEED) {
            ObdParser.parsePerEcu(result.raw, 0x01, pidId)
                .filterNot { reply -> reply.all { it == 0xFF } }
                .maxByOrNull { reply -> reply.fold(0) { a, b -> a * 256 + b } } ?: result.data
        } else {
            result.data
        }
        return definition.decode(data)
    }

    /**
     * Takes what the adapter says the battery is doing.
     *
     * ATRV answers with a decimal and a V — "12.6V" — and clones vary in whether they pad
     * it, echo the command first, or append the prompt, so the number is picked out rather
     * than parsed positionally.
     */
    fun acceptVoltage(raw: String) {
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

        car.file(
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

    // ---------------------------------------------------------------------------------
    // Engine load
    // ---------------------------------------------------------------------------------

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

    /** True once it is settled that this car will not report a usable calculated load. */
    private fun realLoadMissing(): Boolean {
        val known = supported.value
        return PID_LOAD in unsupportedPids || (known.isNotEmpty() && PID_LOAD !in known)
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
    fun withLoadInputs(pids: List<Int>): List<Int> {
        if (PID_LOAD !in pids || !realLoadMissing()) return pids
        val known = supported.value
        return (pids + LOAD_INPUTS.filter { known.isEmpty() || it in known }).distinct()
    }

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

    /**
     * Publishes a derived load figure under its own name.
     *
     * Never written to [PID_LOAD]. A calculated number and a reported one must not share a
     * gauge, or there is no way to tell which is on screen — and this one carries caveats
     * the ECU's own figure does not.
     */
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

    // ---------------------------------------------------------------------------------
    // Mileage
    // ---------------------------------------------------------------------------------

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

    companion object {
        private const val TAG = "CarReadings"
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

        const val PID_VOLTAGE = 0x42

        private const val LOAD_INPUT_MAX_AGE_MS = 6_000L

        /** Counters that stop at their maximum, where full scale is a real answer. */
        internal val COUNTERS = setOf(0x1F, 0x21, 0x30, 0x31, 0x4D, 0x4E)

        private val TEMPERATURES = setOf(0x05, PID_INTAKE_AIR, 0x46, 0x5C)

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
    }
}
