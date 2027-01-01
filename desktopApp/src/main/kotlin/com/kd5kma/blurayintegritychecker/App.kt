package com.kd5kma.blurayintegritychecker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

private val TABS = listOf("Disc Verify", "Bit-Rot Audit", "Settings")
private const val SETTINGS_TAB = 2

@Composable
fun App(ffmpeg: FfmpegSettings) {
    MaterialTheme {
        var tab by rememberSaveable { mutableIntStateOf(0) }
        val status by ffmpeg.status.collectAsState()
        val openSettings = { tab = SETTINGS_TAB }
        Scaffold(
            topBar = {
                PrimaryTabRow(selectedTabIndex = tab) {
                    TABS.forEachIndexed { i, title ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(title) })
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier.padding(padding).padding(24.dp).fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (tab) {
                    0 -> WorkScreen(
                        "Disc Verify",
                        "Compare an HDD rip against its retail disc, stream by stream.",
                        "Start verify", status, openSettings,
                    )
                    1 -> WorkScreen(
                        "Bit-Rot Audit",
                        "Re-hash HDD rips and compare against their verify_manifest.json.",
                        "Start audit", status, openSettings,
                    )
                    else -> SettingsScreen(ffmpeg, status)
                }
            }
        }
    }
}

/** Placeholder for Verify/Audit: ffmpeg guard plus a start button that's gated on readiness. */
@Composable
private fun WorkScreen(
    title: String,
    description: String,
    action: String,
    status: FfmpegPreflight?,
    onOpenSettings: () -> Unit,
) {
    FfmpegGuard(status, onOpenSettings)
    Text(title, style = MaterialTheme.typography.headlineSmall)
    Text(description, style = MaterialTheme.typography.bodyMedium)
    Button(onClick = {}, enabled = status is FfmpegPreflight.Available) { Text(action) }
}

@Composable
private fun FfmpegGuard(status: FfmpegPreflight?, onOpenSettings: () -> Unit) {
    when (status) {
        is FfmpegPreflight.Available -> Unit
        null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Checking ffmpeg…", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        else -> Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("ffmpeg is not ready", style = MaterialTheme.typography.titleMedium)
                    Text(describe(status), style = MaterialTheme.typography.bodyMedium)
                }
                TextButton(onClick = onOpenSettings) { Text("Open Settings") }
            }
        }
    }
}

@Composable
private fun SettingsScreen(ffmpeg: FfmpegSettings, status: FfmpegPreflight?) {
    val saved by ffmpeg.path.collectAsState()
    val saveError by ffmpeg.saveError.collectAsState()
    var draft by remember(saved) { mutableStateOf(saved) }

    Text("Settings", style = MaterialTheme.typography.headlineSmall)
    OutlinedTextField(
        value = draft,
        onValueChange = { draft = it },
        label = { Text("ffmpeg executable") },
        supportingText = { Text("Full path, or \"ffmpeg\" to use PATH. Must support -f streamhash.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { browseForFile()?.let { draft = it } }) { Text("Browse…") }
        Button(onClick = { ffmpeg.setPath(draft) }, enabled = draft.trim() != saved || saveError != null) { Text("Save & detect") }
        OutlinedButton(onClick = ffmpeg::detect, enabled = status != null) { Text("Re-run detection") }
    }
    saveError?.let {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    when (status) {
        null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        is FfmpegPreflight.Available -> {
            Text("Ready: ffmpeg ${status.version}", style = MaterialTheme.typography.titleMedium)
            Text(status.banner, style = MaterialTheme.typography.bodySmall)
        }
        else -> Text(
            describe(status),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private fun describe(status: FfmpegPreflight): String = when (status) {
    is FfmpegPreflight.Available -> "ffmpeg ${status.version}"
    is FfmpegPreflight.Missing -> "Could not start ffmpeg: ${status.message}"
    is FfmpegPreflight.Timeout -> "ffmpeg did not respond within ${status.timeout}."
    is FfmpegPreflight.Failed ->
        if (status.exitCode == null) status.stderr
        else "ffmpeg check failed (exit ${status.exitCode}): ${status.stderr.trim().take(300)}"
}

private fun browseForFile(): String? {
    val dialog = FileDialog(null as Frame?, "Select ffmpeg executable", FileDialog.LOAD)
    try {
        dialog.isVisible = true
        val file = dialog.file ?: return null
        return File(dialog.directory, file).absolutePath
    } finally {
        dialog.dispose()
    }
}
