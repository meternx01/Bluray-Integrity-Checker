package com.kd5kma.blurayintegritychecker

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

fun main() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val ffmpeg = FfmpegSettings(scope)
    application {
        val uiScope = rememberCoroutineScope()
        Window(
            onCloseRequest = {
                // Wait for in-flight ffmpeg checks to kill their process trees before the JVM exits.
                uiScope.launch {
                    scope.coroutineContext.job.cancelAndJoin()
                    exitApplication()
                }
            },
            title = "Bluray Integrity Checker",
        ) {
            App(ffmpeg)
        }
    }
}
