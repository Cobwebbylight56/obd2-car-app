package com.rhys.obd2.data

/**
 * Works out an engine load figure for cars whose ECU will not provide a usable one.
 *
 * The standard's calculated load is airflow now divided by the most airflow this engine
 * could take at this speed, corrected for pressure and temperature. The second term is the
 * problem: peak airflow per rpm is a property of a particular engine, and nothing on the
 * OBD-II port reports it. So the denominator has to come from somewhere else.
 *
 * It is learned. Air mass per revolution — MAF divided by rpm — is very nearly constant for
 * a given throttle opening, so the largest ratio the engine has ever produced is a fair
 * stand-in for its maximum. Every subsequent reading is expressed as a fraction of that.
 *
 * **The bottom of the scale has to be learned too, and getting that wrong is what made the
 * first version of this useless.** Expressing a reading as a plain fraction of the peak
 * assumes an engine taking in no air is at zero load, and no running engine takes in no
 * air. On a petrol engine idling that fraction is perhaps a fifth of peak, which reads
 * wrong but not absurdly. On a diesel it is close to the whole of it — a diesel runs
 * unthrottled and swallows nearly as much air per revolution at idle as at full power,
 * because power comes from fuel rather than from air. A Land Rover Td4 at idle would have
 * shown 100%, which is exactly the reading this exists to replace.
 *
 * So the quietest air-per-revolution seen — the idle floor — anchors zero, and the largest
 * anchors a hundred. What is reported is the engine's position between the two, which is a
 * genuine measure of how hard it is breathing relative to its own range.
 *
 * **On a diesel that is still not the same quantity as load, and the app says so.** Fuel
 * injection quantity is what sets a diesel's load, and it is not a generic parameter.
 * Breathing effort correlates with it under acceleration and barely at all under engine
 * braking. That is worth something, and it is not the ECU's figure, so it appears under
 * its own name with its confidence and its inputs stated and can never be mistaken for one.
 */
class LoadEstimator {

    /** How much the learned range can be trusted yet. */
    enum class Confidence(val label: String) {
        LEARNING("Still learning"),
        FAIR("Rough estimate"),
        GOOD("Estimate"),
    }

    data class Estimate(
        val percent: Double,
        val confidence: Confidence,
        val basis: String,
    )

    private var peakAirPerRev = 0.0
    private var idleAirPerRev = Double.MAX_VALUE
    private var peakDensity = 0.0
    private var idleDensity = Double.MAX_VALUE
    private var airSamples = 0
    private var densitySamples = 0
    private val recentAir = ArrayDeque<Double>()
    private val recentDensity = ArrayDeque<Double>()
    private var throttleLow = Double.MAX_VALUE
    private var throttleHigh = 0.0

    /** Which input won last time, so a gap in the better one doesn't flip the scale. */
    private var lastBasis: String? = null

    /** Highest air-per-revolution seen, exposed for the diagnostic report. */
    val learnedPeak: Double get() = peakAirPerRev

    /** Lowest air-per-revolution seen, which anchors the bottom of the scale. */
    val learnedIdle: Double get() = if (idleAirPerRev == Double.MAX_VALUE) 0.0 else idleAirPerRev

    fun reset() {
        peakAirPerRev = 0.0
        idleAirPerRev = Double.MAX_VALUE
        peakDensity = 0.0
        idleDensity = Double.MAX_VALUE
        airSamples = 0
        densitySamples = 0
        recentAir.clear()
        recentDensity.clear()
        throttleLow = Double.MAX_VALUE
        throttleHigh = 0.0
        lastBasis = null
    }

    /**
     * The figure to show, from whatever the car gives.
     *
     * A stopped engine is at zero load and that is a reading, not a missing input. Treating
     * it as missing made the gauge drop to "throttle position only" every time the engine
     * was switched off, which looked as though the car had never reported airflow.
     */
    fun estimate(
        maf: Double?,
        map: Double?,
        rpm: Double?,
        intakeAirC: Double?,
        throttle: Double?,
    ): Estimate? {
        if (rpm != null && rpm < MIN_RPM) return Estimate(0.0, Confidence.GOOD, "engine not running")
        val result = fromAirflow(maf, rpm)
            ?: fromPressure(map, rpm, intakeAirC)
            ?: fromThrottle(throttle)
        // A single missed airflow reading must not swap in a figure on a different scale.
        if (result != null && lastBasis == AIRFLOW && result.basis != AIRFLOW && maf == null &&
            airSamples > 0 && ++airMisses < MISSES_BEFORE_SWITCH
        ) return null
        if (result?.basis == AIRFLOW) airMisses = 0
        lastBasis = result?.basis ?: lastBasis
        return result
    }

    private var airMisses = 0

    /**
     * The middle of the last three.
     *
     * Airflow and engine speed are read a moment apart, so during a blip of throttle one is
     * fresh and the other isn't, and the ratio jumps to something the engine never did. The
     * ends of the scale only ever widen, so one such jump would spoil it for the session.
     */
    private fun ArrayDeque<Double>.steady(value: Double): Double {
        addLast(value)
        if (size > 3) removeFirst()
        return if (size < 3) value else sorted()[1]
    }

    /**
     * Until the engine has been worked, its ceiling is assumed to be twice its floor.
     *
     * Otherwise the small wobble of an ordinary idle is stretched to fill the whole dial.
     */
    private fun scaled(value: Double, floor: Double, peak: Double): Double {
        val ceiling = maxOf(peak, floor * PROVISIONAL_RATIO)
        return ((value - floor) / (ceiling - floor) * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * @param mafGramsPerSecond mass air flow, PID 10.
     * @param rpm engine speed, PID 0C.
     * @return an estimate, or null when the inputs cannot support one.
     */
    fun fromAirflow(mafGramsPerSecond: Double?, rpm: Double?): Estimate? {
        if (mafGramsPerSecond == null || rpm == null) return null
        // Below a cranking speed the ratio explodes towards infinity and means nothing.
        if (rpm < MIN_RPM || mafGramsPerSecond <= 0.0) return null

        val airPerRev = mafGramsPerSecond / rpm
        val steady = recentAir.steady(airPerRev)
        if (steady > peakAirPerRev) peakAirPerRev = steady
        if (steady < idleAirPerRev) idleAirPerRev = steady
        airSamples++

        return Estimate(
            percent = scaled(airPerRev, idleAirPerRev, peakAirPerRev),
            confidence = when {
                airSamples < LEARNING_SAMPLES || peakAirPerRev < idleAirPerRev * PROVISIONAL_RATIO ->
                    Confidence.LEARNING
                airSamples < CONFIDENT_SAMPLES -> Confidence.FAIR
                else -> Confidence.GOOD
            },
            basis = AIRFLOW,
        )
    }

    /**
     * Second choice: manifold pressure and engine speed, PIDs 0B and 0C.
     *
     * Where a car does not report airflow, it very often reports manifold pressure, and the
     * two are related — the speed-density method every ECU without an airflow meter uses.
     * Air mass per revolution is proportional to manifold absolute pressure divided by
     * intake air temperature in kelvin, so the same learned floor and ceiling work on it.
     *
     * On a turbo diesel boost pressure follows how hard the engine is working closely, and
     * throttle position often doesn't move at all, so this comes before throttle.
     *
     * @param mapKilopascals manifold absolute pressure, PID 0B.
     * @param rpm engine speed, PID 0C.
     * @param intakeAirC intake air temperature, PID 0F. Optional: the correction it makes
     *   is small compared with the pressure swing, so a car that will not report it still
     *   gets a usable figure rather than none.
     */
    fun fromPressure(
        mapKilopascals: Double?,
        rpm: Double?,
        intakeAirC: Double? = null,
    ): Estimate? {
        if (mapKilopascals == null || rpm == null) return null
        if (rpm < MIN_RPM || mapKilopascals <= 0.0) return null

        val kelvin = ((intakeAirC ?: DEFAULT_INTAKE_C) + 273.15).coerceAtLeast(200.0)
        val density = mapKilopascals / kelvin

        val steady = recentDensity.steady(density)
        if (steady > peakDensity) peakDensity = steady
        if (steady < idleDensity) idleDensity = steady
        densitySamples++

        return Estimate(
            percent = scaled(density, idleDensity, peakDensity),
            confidence = when {
                densitySamples < LEARNING_SAMPLES -> Confidence.LEARNING
                else -> Confidence.FAIR
            },
            // Never GOOD. Pressure is a good proxy and it is still a proxy — it does not
            // know how much fuel is being injected, which on a diesel is what load is.
            basis = PRESSURE,
        )
    }

    /**
     * Last resort: the accelerator or throttle position, PID 11.
     *
     * A genuinely poor substitute and labelled as one. Pedal position is a request, not a
     * result — the same pedal at 2000 rpm in top gear and in first is two very different
     * loads — and on a diesel the reading may not correspond to a throttle plate at all.
     *
     * It is offered only because a rough shape is more use than an empty dial, and only
     * when there is no airflow reading to do better with.
     */
    fun fromThrottle(throttlePercent: Double?): Estimate? {
        if (throttlePercent == null) return null
        // A throttle that has never moved is not a throttle reading. Plenty of diesels
        // answer a constant, and a dial stuck at 0% looks like a measurement.
        throttleLow = minOf(throttleLow, throttlePercent)
        throttleHigh = maxOf(throttleHigh, throttlePercent)
        if (throttleHigh - throttleLow < MIN_THROTTLE_TRAVEL) return null
        return Estimate(
            percent = throttlePercent.coerceIn(0.0, 100.0),
            confidence = Confidence.LEARNING,
            basis = "throttle position only",
        )
    }

    private companion object {
        const val MIN_RPM = 400.0
        const val LEARNING_SAMPLES = 60
        const val CONFIDENT_SAMPLES = 400

        const val AIRFLOW = "airflow and engine speed"
        const val PRESSURE = "boost pressure and engine speed"
        const val PROVISIONAL_RATIO = 2.0
        const val MIN_THROTTLE_TRAVEL = 3.0
        const val MISSES_BEFORE_SWITCH = 10

        /**
         * Assumed intake air temperature when the car will not report it.
         *
         * Twenty degrees. The correction it makes is a few per cent across a realistic
         * range, against a pressure swing of two or three to one on a turbo engine, so
         * assuming it is far better than refusing to produce a figure without it.
         */
        const val DEFAULT_INTAKE_C = 20.0
    }
}
