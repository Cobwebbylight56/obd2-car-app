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
            source = "Steps are from Dacia's online Jogger handbook. Yours may differ slightly by version.",
            firstWarning = "It can put itself back on: when you switch off, undo your seat belt, open the " +
                "driver's door or select P. Released doesn't mean it will stay released.",
            sections = listOf(
                Section(
                    title = "Release it",
                    steps = listOf(
                        "Turn the ignition on. With a start button, press it without touching the pedals.",
                        "Press the brake pedal.",
                        "Press the handbrake switch. The lights on the switch and the dashboard go out.",
                    ),
                ),
                Section(
                    title = "Leave it off when parked",
                    steps = listOf(
                        "Put it in gear, or in P.",
                        "Switch the engine off, undo your seat belt and open the driver's door.",
                        "Release the handbrake as above. If it goes back on by itself, release it again.",
                    ),
                    note = "Only the gearbox is holding the car now. Use level ground and chock the wheels. " +
                        "Dacia suggests this for freezing weather, when the brake could stick on.",
                    caution = true,
                ),
                Section(
                    title = "Before it's towed",
                    steps = listOf(
                        "Put it in neutral, or N.",
                        "Turn the ignition on, undo the driver's belt and open the driver's door.",
                        "Press the brake pedal and release the handbrake.",
                        "Close the door and don't lock the car. On a hybrid, wait a minute.",
                    ),
                    note = "Nothing is holding the car after this. Read the towing page in the handbook first: " +
                        "how far and how fast depends on the gearbox.",
                    caution = true,
                ),
                Section(
                    title = "If it won't release",
                    note = "\"Check Parking Brake\" or \"WARNING: Braking System\" on the dashboard means a fault " +
                        "for a Dacia dealer. With a flat battery, charge it first: the handbook gives no way to " +
                        "release this brake by hand.",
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
