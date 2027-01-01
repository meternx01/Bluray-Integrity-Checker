package com.kd5kma.blurayintegritychecker

import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

fun main() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val ffmpeg = FfmpegSettings(scope)
    application {
        Window(
            onCloseRequest = {
                scope.cancel()
                exitApplication()
            },
            title = "Bluray Integrity Checker",
        ) {
            App(ffmpeg)
        }
    }
}
