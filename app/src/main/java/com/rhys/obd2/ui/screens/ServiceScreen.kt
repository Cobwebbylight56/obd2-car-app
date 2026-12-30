package com.rhys.obd2.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rhys.obd2.data.BatteryState
import com.rhys.obd2.data.BatteryTest
import com.rhys.obd2.data.ConnectionState
import com.rhys.obd2.data.ScanState
import com.rhys.obd2.obd.BrakeGuide
import com.rhys.obd2.obd.CarModule
import com.rhys.obd2.obd.ModuleDtc
import com.rhys.obd2.ui.ObdViewModel
import com.rhys.obd2.ui.components.ExplainerCard
import com.rhys.obd2.ui.components.SectionCard
import com.rhys.obd2.ui.components.StatusPill
import com.rhys.obd2.ui.theme.NumericLarge
import com.rhys.obd2.ui.theme.Space
import com.rhys.obd2.ui.theme.Tone
import java.util.Locale

/** The jobs you do to a car, as opposed to the dials you watch. */
@Composable
fun ServiceScreen(viewModel: ObdViewModel, onBack: () -> Unit) {
    val connection by viewModel.connectionState.collectAsState()
    val scan by viewModel.service.scan.collectAsState()
    val battery by viewModel.service.battery.collectAsState()
    val connected = connection is ConnectionState.Connected
    val idle = connected && !scan.running && !battery.running
    // Needs only the adapter. A car whose computer won't answer is often the one whose
    // battery wants testing.
    val adapterOpen = connected || (connection is ConnectionState.Failed && viewModel.repository.isConnected)

    var clearing by remember { mutableStateOf<CarModule?>(null) }
    var confirmBattery by remember { mutableStateOf(false) }
    var confirmScan by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = Space.lg),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        item {
            Spacer(Modifier.height(Space.sm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text("Service", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
        }
        if (!connected) {
            item {
                ExplainerCard(
                    tone = Tone.INFO,
                    text = if (adapterOpen) "The car's computer isn't answering, but the battery test only needs the adapter."
                    else "Connect to the car to use these.",
                )
            }
        }
        item {
            BatteryTestCard(
                state = battery,
                canStart = adapterOpen && !scan.running && !battery.running,
                onStart = { confirmBattery = true },
                onAnswer = { viewModel.service.answerDidItStart(it) },
                onStop = { viewModel.service.cancel() },
            )
        }
        item {
            ControlUnitsCard(
                state = scan,
                canStart = idle,
                onStart = { confirmScan = true },
                onStop = { viewModel.service.cancel() },
                onClear = { clearing = it },
            )
        }
        item { ParkingBrakeCard() }
        item { Spacer(Modifier.height(Space.scrollFooter)) }
    }

    if (confirmBattery) {
        ReadyDialog(
            title = "Before you start",
            text = "This will ask you to start the engine.\n\n" +
                "Sit in the driver's seat. Parking brake on, in neutral or Park, foot on the brake. " +
                "Nobody leaning into the car, and not in a closed garage.",
            onDismiss = { confirmBattery = false },
            onReady = { confirmBattery = false; viewModel.service.startBatteryTest() },
        )
    }
    if (confirmScan) {
        ReadyDialog(
            title = "Is the car parked?",
            text = "Parking brake on, engine off, ignition on, and not in traffic. Leave it like that until " +
                "the scan finishes. A warning light or two may come on meanwhile.",
            onDismiss = { confirmScan = false },
            onReady = { confirmScan = false; viewModel.service.startScan() },
        )
    }

    clearing?.let { module ->
        AlertDialog(
            onDismissRequest = { clearing = null },
            title = { Text("Clear faults in ${module.title}?") },
            text = {
                Text(
                    "This erases the list. It doesn't fix anything, and a fault that's still there " +
                        "comes back. The faults are kept in this car's history here.\n\n" +
                        "Don't use it to turn off a brake or airbag warning you haven't had looked at.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    clearing = null
                    viewModel.service.clear(module)
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { clearing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun BatteryTestCard(
    state: BatteryState,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onAnswer: (started: Boolean) -> Unit = {},
) {
    val finished = !state.running && state.stage == BatteryTest.Stage.DONE
    SectionCard(
        title = "Battery and charging",
        subtitle = "Works on any car the adapter can plug into",
        trailing = if (!finished) null else {
            {
                val worst = state.findings.maxOf { it.verdict }
                StatusPill(worst.label, worst.tone())
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            if (state.running && state.volts != null) {
                Text("%.1f V".format(Locale.UK, state.volts), style = NumericLarge)
            }
            Text(
                batteryPrompt(state),
                style = MaterialTheme.typography.bodyMedium,
                // Read out when it changes: the driver is looking at the ignition, not here.
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            state.findings.forEach { found ->
                ExplainerCard(
                    tone = found.verdict.tone(),
                    text = "%s: %.1f V. %s".format(Locale.UK, found.name, found.volts, found.verdict.label) +
                        "\n${found.meaning}",
                )
            }
            if (finished && state.findings.none { it.name == "Starting" }) {
                Quiet("The adapter didn't catch a clear dip from the starter, so that part isn't judged.")
            }
            if (finished) {
                Quiet("Cheap adapters can read a few tenths of a volt out. Check with a multimeter before buying parts.")
            }
            state.problem?.let { ExplainerCard(tone = Tone.WARNING, text = it) }
            when {
                state.running ->
                    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
                state.stage == BatteryTest.Stage.DID_IT_START ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        OutlinedButton(onClick = { onAnswer(true) }, modifier = Modifier.weight(1f)) { Text("It started") }
                        OutlinedButton(onClick = { onAnswer(false) }, modifier = Modifier.weight(1f)) { Text("It didn't") }
                    }
                else -> Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
                    Text(if (finished) "Test again" else "Test battery")
                }
            }
        }
    }
}

private fun batteryPrompt(state: BatteryState): String = when {
    state.running -> when (state.stage) {
        BatteryTest.Stage.RESTING -> "Measuring the battery at rest. Leave the engine off."
        BatteryTest.Stage.START_ENGINE -> "Start the engine now."
        BatteryTest.Stage.CHARGING -> "Engine running. Measuring the charging."
        else -> "Finishing."
    }
    state.stage == BatteryTest.Stage.DONE -> "Finished."
    state.stage == BatteryTest.Stage.ENGINE_ALREADY_RUNNING ->
        "The engine is running, or was a moment ago. Leave it switched off for a while, then test again."
    state.stage == BatteryTest.Stage.DID_IT_START -> "The voltage never rose. Did the engine start?"
    state.stage == BatteryTest.Stage.TIMED_OUT -> "The engine wasn't started, so only the resting voltage was checked."
    else ->
        "Checks the battery at rest, while the starter turns, and with the alternator charging. " +
            "Start with the engine off, ideally after an hour parked."
}

@Composable
internal fun ControlUnitsCard(
    state: ScanState,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onClear: (CarModule) -> Unit,
) {
    val finished = state.finishedAt != null
    SectionCard(
        title = "All control units",
        subtitle = "ABS, airbags and the rest",
        trailing = when {
            !finished -> null
            state.faultCount > 0 -> {
                { StatusPill("${state.faultCount} fault${if (state.faultCount == 1) "" else "s"}", Tone.WARNING) }
            }
            else -> {
                { StatusPill("${state.modules.size} found", Tone.NEUTRAL) }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            if (state.running) {
                Text(state.step, style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                Quiet(
                    if (state.canStop) "Leave the ignition on and the engine off. The gauges pause until this is done."
                    else "This can't be stopped once it's sent. Leave the ignition on.",
                )
            } else if (!finished) {
                Text(
                    "Looks for faults the engine light doesn't cover. Works on cars from about 2008 on; " +
                        "older ones, including the Freelander 1, use wiring this can't ask.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Quiet("Park, engine off, ignition on. Takes one to three minutes.")
            }

            state.problem?.let { ExplainerCard(tone = Tone.WARNING, text = it) }

            if (finished && state.modules.isEmpty()) {
                Text(
                    "Nothing answered. Some makes put their control units at addresses this doesn't try, " +
                        "or block them at the socket. It doesn't mean there are no faults.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            state.modules.sortedByDescending { it.faults.size }.forEach { module ->
                ModuleRow(module, canClear = finished && canStart, onClear = { onClear(module) })
            }
            if (finished && state.modules.isNotEmpty()) {
                Quiet("Only units that answered are listed. One that's missing hasn't been checked.")
            }

            if (state.running) {
                if (state.canStop) {
                    OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
                }
            } else {
                Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
                    Text(if (finished) "Scan again" else "Scan control units")
                }
            }
        }
    }
}

@Composable
private fun ModuleRow(module: CarModule, canClear: Boolean, onClear: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = Space.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(module.title, style = MaterialTheme.typography.titleSmall)
                module.partNumber?.let { Quiet("Part $it") }
            }
            when {
                !module.faultsRead -> StatusPill("Wouldn't say", Tone.NEUTRAL)
                module.awaitingRetest -> StatusPill("Cleared, not retested", Tone.NEUTRAL)
                module.faults.isEmpty() -> StatusPill("No faults", Tone.ACCENT)
                else -> StatusPill("${module.faults.size} fault${if (module.faults.size == 1) "" else "s"}", Tone.WARNING)
            }
        }
        if (module.awaitingRetest) {
            Quiet("Some checks only run once the car moves. Drive, see that the warning light stays out, then scan again.")
        }
        module.faults.forEach { fault ->
            Text(
                "${fault.code}  ${fault.description}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = Space.xs),
            )
            fault.state()?.let { Quiet(it) }
        }
        if (module.faults.isNotEmpty()) {
            TextButton(onClick = onClear, enabled = canClear) { Text("Clear these") }
        }
    }
}

private fun ModuleDtc.state(): String? = when (failingNow) {
    true -> if (warningLamp) "Failing now, and lighting a warning" else "Failing now"
    false -> "Stored, not failing now"
    null -> null
}

/**
 * Guides for the cars there's a trustworthy source for, and a plain answer for the rest.
 *
 * Works with nothing connected. Somebody whose handbrake is stuck on may well not have the
 * adapter to hand.
 */
@Composable
internal fun ParkingBrakeCard(openGuide: BrakeGuide? = null) {
    var open by remember { mutableStateOf(openGuide?.car) }
    SectionCard(title = "Electronic handbrake", subtitle = "The kind with a switch") {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            BrakeGuide.ALL.forEach { guide ->
                val showing = open == guide.car
                OutlinedButton(
                    onClick = { open = if (showing) null else guide.car },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (showing) "Close ${guide.car} guide" else "${guide.car} guide") }
                if (showing) GuideSteps(guide)
            }
            Text(
                "The app can't release a handbrake itself. Every maker uses its own command, none are " +
                    "published, and a wrong one can damage the brake motor.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Quiet(
                "On any other car, look up the parking brake in its handbook. Never wind or press an " +
                    "electric caliper back by hand. A lever handbrake, like the Freelander 1's, works by cable.",
            )
        }
    }
}

@Composable
private fun GuideSteps(guide: BrakeGuide) {
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        ExplainerCard(tone = Tone.WARNING, text = guide.firstWarning)
        guide.sections.forEach { section ->
            Text(
                section.title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = Space.sm).semantics { heading() },
            )
            // Before the steps. A warning read after the brake is off is too late.
            section.note?.let { note ->
                if (section.caution) ExplainerCard(tone = Tone.WARNING, text = note)
                else Text(note, style = MaterialTheme.typography.bodyMedium)
            }
            section.steps.forEachIndexed { index, step ->
                // One item to a screen reader, so the number is read with its step.
                Row(Modifier.semantics(mergeDescendants = true) { }) {
                    Text("${index + 1}.", Modifier.width(Space.xl), style = MaterialTheme.typography.bodyMedium)
                    Text(step, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Quiet(guide.source)
    }
}

@Composable
private fun ReadyDialog(title: String, text: String, onDismiss: () -> Unit, onReady: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onReady) { Text("Ready") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not yet") } },
    )
}

@Composable
private fun Quiet(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun BatteryTest.Verdict.tone(): Tone = when (this) {
    BatteryTest.Verdict.GOOD -> Tone.ACCENT
    BatteryTest.Verdict.FAIR -> Tone.WARNING
    BatteryTest.Verdict.POOR -> Tone.DANGER
}
