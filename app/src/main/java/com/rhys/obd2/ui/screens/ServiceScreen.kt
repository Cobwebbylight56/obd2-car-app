package com.rhys.obd2.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rhys.obd2.data.BatteryState
import com.rhys.obd2.data.BatteryTest
import com.rhys.obd2.data.ConnectionState
import com.rhys.obd2.data.ScanState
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

    var clearing by remember { mutableStateOf<CarModule?>(null) }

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
            item { ExplainerCard(tone = Tone.INFO, text = "Connect to the car to use these.") }
        }
        item {
            BatteryTestCard(
                state = battery,
                canStart = idle,
                onStart = { viewModel.service.startBatteryTest() },
                onStop = { viewModel.service.cancel() },
            )
        }
        item {
            ControlUnitsCard(
                state = scan,
                canStart = idle,
                onStart = { viewModel.service.startScan() },
                onStop = { viewModel.service.cancel() },
                onClear = { clearing = it },
            )
        }
        item { ParkingBrakeCard() }
        item { Spacer(Modifier.height(Space.scrollFooter)) }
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
internal fun BatteryTestCard(state: BatteryState, canStart: Boolean, onStart: () -> Unit, onStop: () -> Unit) {
    val finished = !state.running && state.stage == BatteryTest.Stage.DONE
    SectionCard(
        title = "Battery and charging",
        subtitle = "Works on any car",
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
                Quiet("The starter's dip was too quick for this adapter to catch, so that part isn't judged.")
            }
            if (finished) {
                Quiet("Cheap adapters can read a few tenths of a volt out. Check with a multimeter before buying parts.")
            }
            state.problem?.let { ExplainerCard(tone = Tone.WARNING, text = it) }
            if (state.running) {
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
            } else {
                Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth()) {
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
        "The engine looks to be running already. Switch it off, wait a minute, then test again."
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
                Quiet("Leave the ignition on and the engine off. The gauges pause until this is done.")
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
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("Stop") }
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
                module.faults.isEmpty() -> StatusPill("No faults", Tone.ACCENT)
                else -> StatusPill("${module.faults.size} fault${if (module.faults.size == 1) "" else "s"}", Tone.WARNING)
            }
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
 * Says plainly why there's no button.
 *
 * Someone looking for this may be about to change their brake pads. What they need to know
 * is that this app can't do it, and what not to do instead.
 */
@Composable
internal fun ParkingBrakeCard() {
    SectionCard(title = "Electronic parking brake", trailing = { StatusPill("Not available", Tone.NEUTRAL) }) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            Text(
                "If your handbrake is a lever on a cable, like the Freelander 1's, there's nothing to " +
                    "release electronically.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "On a car with a parking brake switch, the release command is the manufacturer's own and " +
                    "isn't published. A wrong one can drive the brake motor into its stop, so this app " +
                    "won't guess.",
                style = MaterialTheme.typography.bodyMedium,
            )
            ExplainerCard(
                tone = Tone.WARNING,
                text = "Don't wind or press an electric caliper back by hand; it can wreck the motor. " +
                    "Check the workshop manual first: some cars have a brake service mode you " +
                    "can set from the driver's seat with no tool.",
            )
        }
    }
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
