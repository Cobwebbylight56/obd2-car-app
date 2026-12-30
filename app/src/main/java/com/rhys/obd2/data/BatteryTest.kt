package com.rhys.obd2.data

/**
 * Battery, starter and alternator checked in one go, from the voltage alone.
 *
 * Needs nothing from the car. The adapter measures the battery itself, so this works on any
 * car with the socket, including one whose engine computer isn't answering, which is often
 * exactly the car whose battery you want to test.
 *
 * Pure state machine: feed it a voltage and a time, read the [stage].
 */
class BatteryTest(private val startedAt: Long) {

    enum class Stage { RESTING, START_ENGINE, CHARGING, DID_IT_START, DONE, ENGINE_ALREADY_RUNNING, TIMED_OUT }

    enum class Verdict(val label: String) { GOOD("Good"), FAIR("Worth watching"), POOR("Needs attention") }

    data class Finding(val name: String, val volts: Double, val verdict: Verdict, val meaning: String)

    var stage: Stage = Stage.RESTING
        private set
    var lowestWhileStarting: Double? = null
        private set
    val findings: List<Finding> get() = _findings

    private val _findings = mutableListOf<Finding>()
    private val samples = mutableListOf<Double>()
    private var stageSince = startedAt
    private var resting = 0.0

    fun onVoltage(volts: Double, at: Long) {
        when (stage) {
            Stage.RESTING -> {
                samples += volts
                if (at - stageSince < REST_MS || samples.size < MIN_SAMPLES) return
                resting = median(samples)
                if (resting >= RUNNING_VOLTS) {
                    moveTo(Stage.ENGINE_ALREADY_RUNNING, at)
                    return
                }
                _findings += judgeResting(resting)
                moveTo(Stage.START_ENGINE, at)
            }

            Stage.START_ENGINE -> {
                // Glow plugs and headlights dip it too. Only a drop this deep is the starter.
                if (volts < resting - DIP_VOLTS && volts < CRANKING_BELOW) {
                    lowestWhileStarting = minOf(lowestWhileStarting ?: volts, volts)
                }
                when {
                    // Above rest by a clear margin: the alternator is turning.
                    volts >= resting + RISE_VOLTS && volts >= CHARGING_FROM -> {
                        lowestWhileStarting?.let { _findings += judgeStarting(it) }
                        moveTo(Stage.CHARGING, at)
                    }
                    at - stageSince > START_TIMEOUT_MS -> finishWithoutCharging(at)
                }
            }

            Stage.CHARGING -> {
                samples += volts
                if (at - stageSince < CHARGE_MS || samples.size < MIN_SAMPLES) return
                _findings += judgeCharging(median(samples))
                moveTo(Stage.DONE, at)
            }

            else -> Unit
        }
    }

    /**
     * The voltage never rose. If it dipped, the engine was cranked, and whether it then
     * started decides what that means. If it never dipped, nobody turned the key.
     */
    private fun finishWithoutCharging(at: Long) {
        val low = lowestWhileStarting
        if (low == null) {
            moveTo(Stage.TIMED_OUT, at)
            return
        }
        _findings += judgeStarting(low)
        moveTo(Stage.DID_IT_START, at)
    }

    private fun moveTo(next: Stage, at: Long) {
        stage = next
        stageSince = at
        samples.clear()
    }

    private fun judgeResting(v: Double) = when {
        v >= 12.5 -> Finding("Resting", v, Verdict.GOOD, "Well charged.")
        v >= 12.2 -> Finding(
            "Resting", v, Verdict.FAIR,
            "Partly charged. Normal with the ignition and lights on, or after short trips. " +
                "Test again after a long drive and an hour's rest.",
        )
        else -> Finding(
            "Resting", v, Verdict.POOR,
            "Low. Charge it fully and test again before blaming the battery; if it won't hold " +
                "12.4 V overnight, it is worn out or something is draining it.",
        )
    }

    private fun judgeStarting(v: Double) = when {
        v >= 9.6 -> Finding("Starting", v, Verdict.GOOD, "Held up well while the starter turned.")
        v >= 8.5 -> Finding(
            "Starting", v, Verdict.FAIR,
            "Dropped further than it should. An ageing battery, or a cold morning. A diesel " +
                "pulls harder than a petrol, so test it warm before deciding.",
        )
        else -> Finding(
            "Starting", v, Verdict.POOR,
            "Dropped a long way. A weak battery, a poor connection at the terminals or earth " +
                "strap, or a starter drawing too much. Clean the connections first: it's free.",
        )
    }

    private fun judgeCharging(v: Double) = when {
        v > 15.5 -> Finding(
            "Charging", v, Verdict.POOR,
            "Overcharging, usually the voltage regulator. It will cook the battery.",
        )
        v > 15.2 -> Finding(
            "Charging", v, Verdict.FAIR,
            "On the high side. Some newer cars do this briefly in the cold. Test again once warm.",
        )
        v >= 13.5 -> Finding("Charging", v, Verdict.GOOD, "The alternator is charging normally.")
        v >= 12.9 -> Finding(
            "Charging", v, Verdict.FAIR,
            "A little low. Newer cars do this on purpose to save fuel. On an older one, check " +
                "the belt and connections, then test with the lights and fan on.",
        )
        else -> Finding("Charging", v, Verdict.POOR, "The alternator isn't keeping up. Check the belt, then the alternator.")
    }

    private fun median(values: List<Double>): Double = values.sorted()[values.size / 2]

    companion object {
        const val REST_MS = 5_000L
        const val CHARGE_MS = 10_000L
        const val START_TIMEOUT_MS = 90_000L
        const val MIN_SAMPLES = 5

        /** The engine is running, or was moments ago. Either way it isn't a resting battery. */
        const val RUNNING_VOLTS = 13.2
        const val CHARGING_FROM = 12.9
        const val DIP_VOLTS = 0.7
        const val CRANKING_BELOW = 11.5
        const val RISE_VOLTS = 0.4

        private val PATTERN = Regex("""\d{1,2}\.\d+""")
        private val PLAUSIBLE = 5.0..36.0

        fun notCharging(volts: Double) = Finding(
            "Charging", volts, Verdict.POOR,
            "The voltage never rose with the engine running, so the alternator isn't charging. " +
                "Check the belt first.",
        )

        /** The number in the adapter's ATRV reply, or null when it didn't really answer. */
        fun parseVolts(raw: String): Double? =
            PATTERN.find(raw)?.value?.toDoubleOrNull()?.takeIf { it in PLAUSIBLE }
    }
}
