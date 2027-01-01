package com.kd5kma.blurayintegritychecker

import com.kd5kma.blurayintegritychecker.ffmpeg.FfmpegPreflight
import com.kd5kma.blurayintegritychecker.ffmpeg.checkFfmpeg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences

private const val PATH_KEY = "ffmpegPath"
private const val DEFAULT_PATH = "ffmpeg"

/** User-configured ffmpeg binary, persisted in [prefs], plus the latest [checkFfmpeg] result. */
class FfmpegSettings(
    private val scope: CoroutineScope,
    private val prefs: Preferences = Preferences.userRoot().node("com/kd5kma/blurayintegritychecker"),
) {
    private val _path = MutableStateFlow(prefs.get(PATH_KEY, DEFAULT_PATH))
    val path: StateFlow<String> = _path.asStateFlow()

    private val _status = MutableStateFlow<FfmpegPreflight?>(null)
    /** null while a check is running. */
    val status: StateFlow<FfmpegPreflight?> = _status.asStateFlow()

    private var job: Job? = null

    init {
        detect()
    }

    private val _saveError = MutableStateFlow<String?>(null)
    /** Set when the last [setPath] couldn't persist; the path still applies for this session. */
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    fun setPath(value: String) {
        val p = value.trim().ifEmpty { DEFAULT_PATH }
        _saveError.value = try {
            prefs.put(PATH_KEY, p)
            prefs.flush()
            null
        } catch (e: BackingStoreException) {
            "Couldn't save ffmpeg path; it will reset on restart. (${e.message})"
        }
        _path.value = p
        detect()
    }

    fun detect() = synchronized(this) {
        job?.cancel()
        _status.value = null
        val p = _path.value
        job = scope.launch {
            val result = checkFfmpeg(listOf(p))
            synchronized(this@FfmpegSettings) {
                if (coroutineContext[Job]?.isActive == true) {
                    _status.value = result
                }
            }
        }
    }
}
