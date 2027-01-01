package com.kd5kma.blurayintegritychecker

import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.util.prefs.AbstractPreferences
import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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

    @Test
    fun flushFailureSurfacesSaveErrorAndClearsOnNextSave(): Unit = runBlocking {
        val prefs = FlakyPrefs()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val settings = FfmpegSettings(scope, prefs)
            prefs.failFlush = true
            settings.setPath("C:/a/ffmpeg.exe")
            assertNotNull(settings.saveError.value)
            assertEquals("C:/a/ffmpeg.exe", settings.path.value) // still applied for this session

            prefs.failFlush = false
            settings.setPath("C:/a/ffmpeg.exe")
            assertNull(settings.saveError.value)
        } finally {
            scope.cancel()
        }
    }

    /** In-memory node whose flush can be made to fail like an unwritable registry/backing store. */
    private class FlakyPrefs : AbstractPreferences(null, "") {
        var failFlush = false
        private val map = mutableMapOf<String, String>()
        override fun putSpi(key: String, value: String) { map[key] = value }
        override fun getSpi(key: String): String? = map[key]
        override fun removeSpi(key: String) { map.remove(key) }
        override fun removeNodeSpi() = Unit
        override fun keysSpi(): Array<String> = map.keys.toTypedArray()
        override fun childrenNamesSpi(): Array<String> = emptyArray()
        override fun childSpi(name: String): AbstractPreferences = throw UnsupportedOperationException()
        override fun syncSpi() = Unit
        override fun flushSpi() { if (failFlush) throw BackingStoreException("store is read-only") }
    }
}
