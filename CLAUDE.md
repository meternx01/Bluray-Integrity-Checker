# CLAUDE.md — Bluray Integrity Checker

## Project Overview
A Windows-first **Kotlin/JVM + Compose Multiplatform Desktop** application (`com.kd5kma.blurayintegritychecker`) that verifies HDD Blu-ray folder rips against physical retail discs at the elementary stream payload level using an external **BYO FFmpeg** binary (`-c copy -f streamhash`).

Read `VERIFICATION_GUIDELINES.md` before implementing verification logic, parsing, or subprocess orchestration.

## Repository Structure
- `shared/` — Headless verification engine (pure Kotlin/JVM logic: `streamhash` v2 parser, Tier 1/2/3 pipeline, FFmpeg runner, manifest serialization). Keep UI dependencies out of this module.
- `desktopApp/` — Compose Multiplatform Desktop UI. Subscribes to `StateFlow` updates from the verification engine; hosts the app-level `CoroutineScope(SupervisorJob() + Dispatchers.IO)` and calls `shutdown()` on window `onCloseRequest`.

## Build & Test Commands
- Run engine unit tests: `./gradlew :shared:jvmTest`
- Run desktop app: `./gradlew :desktopApp:run`
- Hot reload (UI): `./gradlew :desktopApp:hotRun --auto`

## Architecture & Coding Rules
- **Desktop-only / No mobile patterns:** Do not introduce `WorkManager`, Android `ViewModel`, `expect`/`actual` mobile abstractions, or Room/SQLDelight for V1.
- **No bundled FFmpeg:** Always invoke a user-configured external `ffmpeg` executable via `ProcessBuilder` with `-nostdin` and `-hash sha256`.
- **Concurrency:** Use the producer-consumer `Channel` model (one producer coroutine per optical drive, one sequential HDD consumer coroutine). Explicitly call `channel.close()` after all producers finish via `joinAll()`.
- **Subprocess safety:** Consume `stdout` and `stderr` concurrently and call `process.destroyForcibly()` in a `finally` block on cancellation or failure.
- **Errors as data:** Return sealed/data result types (`MATCH`, `PATCHED_METADATA`, `MISMATCH`, `PARSE_ERR`, `IO_ERR`) rather than letting per-file exceptions cancel the scan.
- **Case-insensitive pairing:** Normalize BDMV relative paths/filenames to lowercase when matching disc entries to HDD entries.
- **Storage:** V1 persists per-disc `verify_manifest.json` files next to each rip folder—no SQL database required.

## Workflow Conventions
- **Branch per story:** Never commit directly to `main` or `develop`. Before making changes for a new story, create and switch to a feature branch off `develop` (e.g., `feat/story-2-ffmpeg-runner`).
- **Story-sized diffs:** Keep changes granular and focused on one story per branch/PR, with unit tests in `shared/src/jvmTest`.
- **Commit discipline:** Do not run `git commit` or `git push` unless explicitly asked; leave changes ready for review.