package com.rhys.obd2.obd

/**
 * How to work an electronic handbrake by hand, for one particular car.
 *
 * Nothing here is sent to the car. Every step comes from the source named on the guide, and
 * a guide without one doesn't belong here: somebody will do this with a wheel chocked and
 * their hands near a brake.
 */
data class BrakeGuide(
    val car: String,
    val source: String,
    /** Read before any of the steps, because it changes how safe they are. */
    val firstWarning: String,
    val sections: List<Section>,
) {
    data class Section(
        val title: String,
        val steps: List<String> = emptyList(),
        val note: String? = null,
        /** True when the note is about somebody getting hurt or the car rolling. */
        val caution: Boolean = false,
    )

    companion object {
        /**
         * Dacia Jogger with the handbrake switch.
         *
         * From www.user-manual.dacia.com, "Electronic parking brake" and "Towing: breakdown",
         * read December 2026. The handbook gives no service mode for brake work. Owners
         * describe one, but it could not be confirmed, so the guide says that and stops.
         */
        val DACIA_JOGGER = BrakeGuide(
            car = "Dacia Jogger",
            source = "For Joggers with a handbrake switch, not a lever. Steps are from Dacia's online handbook, " +
                "which differs a little by model year, so check the one for your car. The advice on " +
                "chocks and rear brake work is ours.",
            firstWarning = "The car can roll as soon as this brake is off. Use level ground, chock the wheels and " +
                "keep people clear. The brake can also put itself back on when you switch off, undo your " +
                "seat belt, open the driver's door or select P, so keep hands away from it.",
            sections = listOf(
                Section(
                    title = "Release it",
                    steps = listOf(
                        "Turn the ignition on. With a start button, press it without touching the pedals.",
                        "Keep your foot on the brake and press the handbrake switch down. Don't pull it: " +
                            "pulling puts the brake on.",
                        "Check the lights on the switch and dashboard have gone out.",
                    ),
                ),
                Section(
                    title = "Put it back on",
                    note = "Always check before you get out. It doesn't come on by itself if the engine stalls or " +
                        "Stop & Start cuts in. A beep and \"WARNING: Apply Parking Brake\" mean it's off.",
                    caution = true,
                    steps = listOf(
                        "With the car stopped, pull the handbrake switch and let go.",
                        "Check the lights on the switch and dashboard come on.",
                    ),
                ),
                Section(
                    title = "Leave it off when parked",
                    note = "Only the gearbox holds the car this way. Dacia describes it for freezing weather, when " +
                        "the brake could stick on. Do it only on level ground with the wheels chocked. " +
                        "The car may beep to say the brake is off.",
                    caution = true,
                    steps = listOf(
                        "Put it in gear, or in P.",
                        "Switch the engine off, undo your seat belt and open the driver's door.",
                        "Release the handbrake as above. If it goes back on by itself, release it again.",
                    ),
                ),
                Section(
                    title = "Before it's towed",
                    note = "Nothing holds the car after this. Automatic or hybrid: have it carried on a trailer or " +
                        "flatbed, unless the handbook for your exact car says it can be towed on its " +
                        "wheels. Any Jogger: Dacia advises no more than 16 mph. With the engine off, the " +
                        "brakes and steering are much heavier.",
                    caution = true,
                    steps = listOf(
                        "Chock the wheels, or have the car secured to the recovery vehicle.",
                        "Turn the ignition on. With a start button, hold it for about two seconds without " +
                            "touching the pedals.",
                        "Keep your foot on the brake and select neutral, or N. In an automatic this can " +
                            "release the handbrake straight away.",
                        "Undo the driver's belt and open the driver's door. If the handbrake light is still " +
                            "on, press the brake pedal and release the handbrake.",
                        "Close the door and don't lock the car. Leave the key in the ignition, or the key " +
                            "card in the car, or the steering can lock. On a hybrid, wait about a minute.",
                        "Afterwards, put the handbrake on and select first gear or P. If you used a start " +
                            "button, hold it for more than two seconds without touching the brake, or the " +
                            "battery can go flat.",
                    ),
                ),
                Section(
                    title = "If there's a warning, or it won't release",
                    note = "\"WARNING: Braking System\" means stop as soon as it's safe. For that, \"Check battery\" or " +
                        "\"Electric System Failure\", put the car in first gear or P, or pull the handbrake " +
                        "switch for about 10 seconds. Chock the wheels on a slope, then call a Dacia dealer. " +
                        "\"Check Parking Brake\" also means a dealer straight away. The handbook gives no " +
                        "way to release this brake without the switch.",
                    caution = true,
                ),
                Section(
                    title = "Working on the rear brakes",
                    note = "The steps above are not enough. The brake can move by itself while your fingers are in " +
                        "there. The Jogger has drums at the back, and Dacia's handbook gives no service mode for " +
                        "them. Owners describe one using the pedal and switch, but it isn't confirmed, so it's " +
                        "not here. Ask a Dacia dealer for the procedure before taking a drum off.",
                    caution = true,
                ),
            ),
        )

        val ALL: List<BrakeGuide> = listOf(DACIA_JOGGER)
    }
}
