package com.kd5kma.blurayintegritychecker.ffmpeg

import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

/** destroyForcibly() is async; give the fake a moment to exit, then fail if one is still alive. */
internal fun assertNoLiveChildren() {
    // Only java children are fakes; Windows also parents a conhost.exe to the test worker.
    val fakes = { ProcessHandle.current().children().filter { p ->
        val cmd = p.info().command().orElse(null) ?: return@filter false
        Path.of(cmd).fileName.toString().startsWith("java")
    } }
    fakes().forEach { it.onExit().completeOnTimeout(null, 5, TimeUnit.SECONDS).join() }
    val alive = fakes().filter { it.isAlive }.map { it.info().command().orElse("?") }.toList()
    assertTrue(alive.isEmpty(), "still alive: $alive")
}

/** Suspends until a fake (java) child process is running, so a test can cancel mid-hash. */
internal suspend fun awaitJavaChild() {
    repeat(150) {
        val spawned = ProcessHandle.current().children().anyMatch { c ->
            c.isAlive && c.info().command().map { Path.of(it).fileName.toString().startsWith("java") }.orElse(false)
        }
        if (spawned) return
        delay(100.milliseconds)
    }
    fail("fake ffmpeg never started")
}

/** Stand-in for ffmpeg, launched as a child JVM. `args[0]` is the mode; the rest is the ffmpeg argv. */
object FakeFfmpeg {
    val INPUT: Path = Path.of("fake.m2ts")

    const val TAIL_MARKER = "TAIL-END"

    fun command(vararg mode: String): List<String> = listOf(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"),
        FakeFfmpeg::class.java.name,
    ) + mode

    private fun fixture() = FakeFfmpeg::class.java.getResource("/streamhash/tng-s2d1-00000.m2ts.txt")!!.readText()

    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "ok" -> {
                if (args.drop(1) != streamHashArgs(INPUT)) {
                    System.err.println("unexpected argv: ${args.toList()}")
                    exitProcess(99)
                }
                print(fixture())
            }
            "flood" -> {
                System.err.write(ByteArray(4 shl 20) { 'x'.code.toByte() })
                System.err.print(TAIL_MARKER)
                System.err.flush()
                print(fixture())
            }
            "bloat" -> System.out.write(ByteArray(2 shl 20) { '0'.code.toByte() })
            // Grandchild inherits our stdout/stderr, so killing only this process would leave the pipes open.
            "tree" -> {
                val grandchild = ProcessBuilder(command("hang")).inheritIO().start()
                Files.writeString(Path.of(args[1]), grandchild.pid().toString())
                Thread.sleep(Long.MAX_VALUE)
            }
            "fail" -> {
                System.err.println("boom")
                exitProcess(1)
            }
            // "version-nomux" mimics an old build: valid banner, but `-h muxer=streamhash` is unknown (still exit 0).
            "version", "version-nomux" -> when (args.drop(1)) {
                VERSION_ARGS -> {
                    println("ffmpeg version 7.1-test Copyright (c) 2000-2024 the FFmpeg developers")
                    println("built with fake")
                }
                MUXER_PROBE_ARGS ->
                    if (args[0] == "version") println("Muxer streamhash [Per-stream hash testing]:")
                    else System.err.println("Unknown format 'streamhash'.")
                else -> {
                    System.err.println("unexpected argv: ${args.toList()}")
                    exitProcess(99)
                }
            }
            "garbage" -> print("not streamhash")
            "hang" -> {
                System.err.println("partial")
                System.err.flush()
                Thread.sleep(Long.MAX_VALUE)
            }
        }
        System.out.flush()
    }
}
