package com.kd5kma.blurayintegritychecker.ffmpeg

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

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
