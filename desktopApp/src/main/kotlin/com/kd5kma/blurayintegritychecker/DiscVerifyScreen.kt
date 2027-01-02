package com.kd5kma.blurayintegritychecker

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import com.kd5kma.blurayintegritychecker.verify.DiscProgress
import com.kd5kma.blurayintegritychecker.verify.DiscReport
import com.kd5kma.blurayintegritychecker.verify.DiscStatus
import com.kd5kma.blurayintegritychecker.verify.FileResult
import com.kd5kma.blurayintegritychecker.verify.FileStatus
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun DiscVerifyScreen(
    controller: DiscVerifyController,
    ffmpeg: FfmpegSettings,
    status: FfmpegPreflight?,
    onOpenSettings: () -> Unit,
) {
    val s by controller.state.collectAsState()
    val uiScope = rememberCoroutineScope()
    var pickError by remember { mutableStateOf<String?>(null) }
    val pick = { set: (String) -> Unit ->
        uiScope.launch {
            try {
                FileKit.openDirectoryPicker()?.file?.absolutePath?.let(set)
                pickError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pickError = "Folder picker failed: ${e.message}"
            }
        }
        Unit
    }

    FfmpegGuard(status, onOpenSettings)
    Text("Disc Verify", style = MaterialTheme.typography.headlineSmall)
    Text("Compare an HDD rip against its retail disc, stream by stream.", style = MaterialTheme.typography.bodyMedium)

    PathField("Disc root (e.g. D:\\)", s.discPath, controller::setDiscPath, !s.running) { pick(controller::setDiscPath) }
    PathField("HDD rip folder", s.hddPath, controller::setHddPath, !s.running) { pick(controller::setHddPath) }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { (status as? FfmpegPreflight.Available)?.let { controller.start(it, ffmpeg.path.value) } },
            enabled = status is FfmpegPreflight.Available && !s.running && s.discPath.isNotBlank() && s.hddPath.isNotBlank(),
        ) { Text("Start verify") }
        OutlinedButton(onClick = { uiScope.launch { controller.cancel() } }, enabled = s.running) { Text("Cancel") }
    }

    // Shown independently so a stale picker failure never hides validation, scan or cancel errors.
    listOfNotNull(pickError, s.error).forEach {
        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
    s.labelWarning?.let { warning ->
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("$warning Is this the right disc?", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    onClick = { (status as? FfmpegPreflight.Available)?.let { controller.start(it, ffmpeg.path.value, ignoreLabel = true) } },
                    enabled = status is FfmpegPreflight.Available,
                ) { Text("Verify anyway") }
            }
        }
    }
    if (s.running) Progress(s.progress)
    s.result?.let { Summary(it) }
}

@Composable
private fun PathField(label: String, value: String, onChange: (String) -> Unit, enabled: Boolean, onBrowse: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            label = { Text(label) },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = onBrowse, enabled = enabled) { Text("Browse…") }
    }
}

@Composable
private fun Progress(p: DiscProgress?) {
    val done = p?.results?.size ?: 0
    val total = p?.total ?: 0
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (total > 0) {
            Text("$done / $total files", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
        } else {
            Text("Scanning inventory…", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        p?.results?.lastOrNull()?.let { Text(it.key, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Non-MATCH/SKIP_SMALL rows, hard failures first so they're visible without scrolling; ties keep path order. */
internal fun problemRows(r: DiscReport): List<FileResult> =
    r.results
        .filter { it.status != FileStatus.MATCH && it.status != FileStatus.SKIP_SMALL }
        .sortedBy {
            when (it.status) {
                FileStatus.PARSE_ERR, FileStatus.MISMATCH -> 0
                FileStatus.IO_ERR -> 1
                else -> 2
            }
        }

@Composable
private fun Summary(r: DiscReport) {
    val color = when (r.status) {
        DiscStatus.PASSED -> MaterialTheme.colorScheme.primary
        DiscStatus.PASSED_WITH_WARNINGS -> MaterialTheme.colorScheme.tertiary
        DiscStatus.FAILED, null -> MaterialTheme.colorScheme.error
    }
    val problems = problemRows(r)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${r.pair.volumeLabel}: ${r.status ?: "INCOMPLETE"}", color = color, style = MaterialTheme.typography.titleMedium)
            Text(
                r.results.groupingBy { it.status }.eachCount().entries.joinToString("  ·  ") { "${it.key} ${it.value}" },
                style = MaterialTheme.typography.bodyMedium,
            )
            r.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            if (problems.isNotEmpty()) {
                val listState = rememberLazyListState()
                Box(Modifier.heightIn(max = 240.dp)) {
                    LazyColumn(Modifier.padding(end = 12.dp), state = listState) {
                        items(problems) { f ->
                            Text(
                                "${f.key} — ${f.status}${f.detail?.let { " — $it" } ?: ""}",
                                color = if (f.status == FileStatus.PATCHED_METADATA) Color.Unspecified else MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).matchParentSize().wrapContentWidth(Alignment.End),
                    )
                }
            }
        }
    }
}
