package com.rhys.obd2.ui.screens

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rhys.obd2.data.ConnectionState
import com.rhys.obd2.data.FreezeFrame
import com.rhys.obd2.data.UnitSystem
import com.rhys.obd2.data.Units
import com.rhys.obd2.obd.Dtc
import com.rhys.obd2.obd.DtcSeverity
import com.rhys.obd2.obd.DtcStatus
import com.rhys.obd2.ui.ObdViewModel
import com.rhys.obd2.ui.components.ExplainerCard
import com.rhys.obd2.ui.components.InfoRow
import com.rhys.obd2.ui.components.SectionCard
import com.rhys.obd2.ui.components.StatusPill
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import com.rhys.obd2.ui.theme.Tone
import com.rhys.obd2.ui.theme.color
import com.rhys.obd2.ui.components.ScreenHeader
import com.rhys.obd2.obd.KnownIssues

@Composable
fun DtcScreen(viewModel: ObdViewModel, onLookup: () -> Unit) {
    val connection by viewModel.connectionState.collectAsState()
    val snapshot by viewModel.dtcs.collectAsState()
    val frame by viewModel.freezeFrame.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val units by viewModel.settings.units.collectAsState()
    val readFailed by viewModel.codeReadFailed.collectAsState()

    var confirmClear by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                title = "Fault codes",
                subtitle = snapshot?.let { found ->
                    val expected = found.all.count { viewModel.modificationExplaining(it.code) != null }
                    "${found.total} code${if (found.total == 1) "" else "s"} found" +
                        if (expected > 0) ", $expected expected on this car" else ""
                },
            ) {
                if (busy != null) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    StatusPill(
                        if (snapshot?.milOn == true) "Engine light on" else "Light off",
                        if (snapshot?.milOn == true) Tone.DANGER else Tone.ACCENT,
                    )
                }
            }
        }

        if (connection !is ConnectionState.Connected) {
            item {
                ExplainerCard(
                    tone = Tone.INFO,
                    text = "Connect to the car to read fault codes.",
                )
            }
            item {
                OutlinedButton(onClick = onLookup, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Search, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Look up a code without connecting")
                }
            }
            return@LazyColumn
        }

        item {
            // Reading codes is the primary action and gets the full width; report and
            // clear share the row below.
            //
            // All three abreast could not work. After a leading icon and Material's own
            // button padding, a third of a phone's width leaves roughly thirty points for
            // the label — so "Report" wrapped, stranding its final letter on a second
            // line. Squeezing the text would have been treating the symptom; these are not
            // three equal actions, and laying them out as though they were is what created
            // the problem.
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.refreshDtcs() },
                    enabled = busy == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Read codes", maxLines = 1)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                viewModel.saveReport()?.let { shareReport(context, it) }
                            }
                        },
                        enabled = busy == null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Share, contentDescription = null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Report", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = { confirmClear = true },
                        enabled = busy == null && (snapshot?.stored?.isNotEmpty() == true || snapshot?.pending?.isNotEmpty() == true),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Tone.DANGER.color()),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Clear", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        if (readFailed) {
            item {
                ExplainerCard(
                    tone = Tone.WARNING,
                    text = "The car didn't answer the last time the codes were read" +
                        if (snapshot == null) ", so there may be faults that aren't shown. Try again."
                        else ". What's below is from the time before. Try again.",
                )
            }
        }

        val current = snapshot
        if (current == null) {
            item {
                ExplainerCard(
                    tone = Tone.INFO,
                    text = "Tap Read codes. The app checks all three lists the car keeps: confirmed " +
                        "faults, pending ones that haven't happened often enough to turn the light on " +
                        "yet, and permanent emissions codes that a scan tool can't erase.",
                )
            }
        } else if (current.total == 0) {
            item {
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Tone.ACCENT.color(), modifier = Modifier.size(28.dp))
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("No fault codes stored", fontWeight = FontWeight.SemiBold)
                            Text(
                                "The engine management system isn't reporting any faults.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        } else {
            listOf(
                Triple("Confirmed faults", current.stored, DtcStatus.STORED),
                Triple("Pending faults", current.pending, DtcStatus.PENDING),
                Triple("Permanent codes", current.permanent, DtcStatus.PERMANENT),
            ).forEach { (title, codes, status) ->
                if (codes.isNotEmpty()) {
                    item {
                        Column {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                            )
                            Text(
                                status.explanation,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // Sorted worst-first so the code that matters is the one you see.
                    // Anything a declared modification accounts for goes last, whatever it is.
                    for (dtc in codes.sortedWith(
                        compareBy({ viewModel.modificationExplaining(it.code) != null }, { it.severity.ordinal }),
                    )) {
                        item(key = "${status.name}-${dtc.code}") { DtcCard(dtc, viewModel) }
                    }
                }
            }
        }

        frame?.let { item { FreezeFrameCard(it, units) } }

        item { Spacer(Modifier.height(32.dp)) }
    }

    if (confirmClear) {
        ClearDialog(
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                viewModel.clearDtcs()
            },
        )
    }
}

@Composable
private fun DtcCard(dtc: Dtc, viewModel: ObdViewModel) {
    var expanded by remember { mutableStateOf(false) }

    // A code a declared modification accounts for is not a fault on this car. It is still
    // listed — hiding it would leave the owner unable to tell "expected" from "the app
    // stopped looking" — but it drops to neutral and says which change explains it, so it
    // does not sit at the top of the list in red for the rest of the car's life.
    val vehicle by viewModel.currentVehicle.collectAsState()
    val explained = remember(dtc.code, vehicle?.key, vehicle?.modifications) {
        viewModel.modificationExplaining(dtc.code)
    }
    val tone = if (explained != null) Tone.NEUTRAL else severityTone(dtc.severity)

    // Two things the car itself cannot tell you.
    //
    // How often this code has happened before, which the ECU forgets the moment codes are
    // cleared; and what it usually turns out to be on this particular model, which the
    // generic description never says.
    val previous = remember(dtc.code) { viewModel.codeHistory(dtc.code) }
    val known = remember(dtc.code) {
        KnownIssues.issuesForCode(viewModel.currentModelId(), dtc.code)
    }

    SectionCard(modifier = Modifier.clickable { expanded = !expanded }) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        dtc.code,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                        color = tone.color(),
                    )
                    Text(
                        dtc.description,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Icon(
                    Icons.Filled.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            explained?.let {
                Spacer(Modifier.height(8.dp))
                ExplainerCard(
                    tone = Tone.NEUTRAL,
                    text = "Expected on this car: $it. That change is known to set this code, so " +
                        "it isn't treated as a new fault. Emissions equipment that is missing or " +
                        "obviously modified can fail an MOT even with the engine light off.",
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusPill(if (explained != null) "Expected" else dtc.severity.label, tone)
                if (previous.size > 1) {
                    Spacer(Modifier.width(6.dp))
                    StatusPill("Seen ${previous.size}×", Tone.WARNING)
                }
                if (dtc.manufacturerSpecific) {
                    StatusPill("Maker-specific", Tone.INFO)
                }
            }

            AnimatedVisibility(expanded) {
                Column(Modifier.padding(top = 12.dp)) {
                    InfoRow("System", dtc.system.label)
                    InfoRow("Status", dtc.status.label)
                    InfoRow(
                        "Code type",
                        if (dtc.manufacturerSpecific) "Manufacturer-defined" else "Generic (SAE standard)",
                    )
                    dtc.advice?.let {
                        Spacer(Modifier.height(8.dp))
                        ExplainerCard(text = it, tone = tone)
                    }

                    if (previous.size > 1) {
                        Spacer(Modifier.height(8.dp))
                        ExplainerCard(
                            tone = Tone.WARNING,
                            text = "This code has appeared ${previous.size} times on this car, " +
                                "first on ${historyDate(previous.last())} and most recently on " +
                                "${historyDate(previous.first())}.\n\n" +
                                "A fault that keeps coming back after being cleared is a " +
                                "different problem from one that has just appeared — usually it " +
                                "means the cause was never addressed. The car cannot tell you " +
                                "this: clearing codes wipes them from the ECU.",
                        )
                    }

                    known.forEach { issue ->
                        Spacer(Modifier.height(8.dp))
                        ExplainerCard(
                            tone = Tone.INFO,
                            text = "On this model: ${issue.title.lowercase()} is a " +
                                "${issue.confidence.label.lowercase()} cause of this code.\n\n" +
                                issue.detail +
                                (issue.typicalMileage?.let { "\n\nTypically appears around $it miles." } ?: "") +
                                "\n\nCommonly reported, not a diagnosis of your car.",
                        )
                    }
                    if (dtc.manufacturerSpecific) {
                        Spacer(Modifier.height(8.dp))
                        ExplainerCard(
                            tone = Tone.INFO,
                            text = "This code is defined by the manufacturer rather than the OBD-II " +
                                "standard, so the same number means different things on different makes. " +
                                "Look it up together with your car's make, model and engine.",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FreezeFrameCard(frame: FreezeFrame, units: UnitSystem) {
    SectionCard(
        title = "Freeze frame",
        subtitle = frame.triggerCode?.let { "Captured when $it was stored" }
            ?: "Conditions when the fault was recorded",
    ) {
        Column {
            ExplainerCard(
                tone = Tone.INFO,
                text = "This is a snapshot of what the engine was doing at the exact moment the fault " +
                    "was stored. Cold or hot, idling or under load, lean or rich — it usually narrows " +
                    "the cause far more than the code alone.",
            )
            Spacer(Modifier.height(10.dp))
            frame.values.forEach { (pid, readings) ->
                val reading = readings.firstOrNull() ?: return@forEach
                val converted = Units.convert(reading.value, reading.unit, units)
                InfoRow(
                    pid.name,
                    reading.text ?: "${Units.format(converted.value, converted.unit)} ${converted.unit}".trim(),
                )
            }
        }
    }
}

@Composable
private fun ClearDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear fault codes?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This erases the stored and pending codes, the freeze frame data, and turns the engine light off.")
                Text(
                    "It does not repair anything. If the fault is still there the light will come back, " +
                        "usually within a few dozen miles.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "It also resets the car's own emissions self-tests, which take a few drives to " +
                        "finish again. Until they have, no codes doesn't mean no faults. (A UK MOT " +
                        "checks the engine light, not these.)",
                    style = MaterialTheme.typography.bodySmall,
                    color = Tone.WARNING.color(),
                )
                Text(
                    "This is the only record of these codes. Tap Cancel and then Report to save " +
                        "the codes, freeze frame and readiness state to a file you can keep or send " +
                        "to a garage.",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Tone.DANGER.color()),
            ) { Text("Clear codes") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Maps a severity to a meaning, not to a colour. Which hue that meaning wears is the
 * theme's business, and keeping the two apart is what lets this stay a plain function.
 */
private fun severityTone(severity: DtcSeverity): Tone = when (severity) {
    DtcSeverity.CRITICAL, DtcSeverity.SERIOUS -> Tone.DANGER
    DtcSeverity.MODERATE -> Tone.WARNING
    DtcSeverity.MINOR, DtcSeverity.UNKNOWN -> Tone.INFO
}

/**
 * Hands the saved report to whatever the user wants to send it with.
 *
 * Plain text rather than an attachment-only type so that mail clients and messengers
 * offer to inline it — a mechanic is far more likely to read a pasted report than to
 * open an attachment from a stranger's phone.
 */
private fun shareReport(context: android.content.Context, file: java.io.File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Vehicle diagnostic report")
        putExtra(Intent.EXTRA_TEXT, runCatching { file.readText() }.getOrDefault(""))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share diagnostic report"))
}

private fun historyDate(timestamp: Long): String =
    java.text.SimpleDateFormat("d MMMM yyyy", java.util.Locale.UK).format(java.util.Date(timestamp))
