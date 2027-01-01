package com.kd5kma.blurayintegritychecker

import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FfmpegSettingsTest {
    @Test
    fun persistsPathAndReportsMissingBinary(): Unit = runBlocking {
        val prefs = Preferences.userRoot().node("com/kd5kma/blurayintegritychecker/test-${System.nanoTime()}")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val bogus = "Z:/definitely/not/ffmpeg-${System.nanoTime()}.exe"
            FfmpegSettings(scope, prefs).setPath("  $bogus  ")

            val reloaded = FfmpegSettings(scope, prefs)
            assertEquals(bogus, reloaded.path.value)
            assertIs<FfmpegPreflight.Missing>(reloaded.status.first { it != null })
        } finally {
            scope.cancel()
            prefs.removeNode()
        }
    }
}
