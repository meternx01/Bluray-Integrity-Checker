# Blu-ray Disc-to-HDD Verification Tool — Engineering Guidelines

## 1. Objective
Verify that an HDD Blu-ray folder rip matches its physical retail disc at the **media payload level** without false positives caused by decrypter metadata patches or container-level transport header differences, and without resorting to slow CPU-bound full video decoding unless a mismatch is detected.

## 2. Operating Modes
1. **Disc vs. HDD Verification (Primary):** Runs the full 3-tier pipeline (`index.bdmv`/`.clpi` exact hash, soft check on `MovieObject.bdmv`/`.mpls`, size bucketing, and `streamhash` payload comparison).
2. **Decode Fallback (On Mismatch Only):** Runs a single-source FFmpeg error check (`-f null -`) against the flagged source(s) to isolate whether the **physical disc** or the **HDD copy** is damaged.
3. **Standalone Manifest / Bit-Rot Audit (Optional Future Mode):** Re-hashes only the HDD copy against a saved `verify_manifest.json` when the optical disc is not in the drive.

## 3. Dependencies & Licensing (BYO FFmpeg)
- **Local Binary Only (No Bundling):** Do not package or redistribute `ffmpeg` inside the application. Point to a user-installed external binary via an explicit configurable path (with a `PATH` fallback).
  - *Licensing Note:* Invoking an unmodified external `ffmpeg` executable as a separate CLI child process (`ProcessBuilder`) keeps FFmpeg's GPL redistribution obligations separate from the Kotlin orchestration app.
- **Target Version:** Stable release **`ffmpeg` 9.1** (`n9.1-latest-win64-gpl-9.1` on Windows / equivalent static build elsewhere).
- **Preflight Check:** Before starting a scan, run `ffmpeg -version` to confirm the binary exists, is executable, and supports `-f streamhash`. Surface a file-picker fallback in Compose Desktop if missing.
- **Stream Hash Algorithm:** Use `SHA256` (`-hash sha256`) with `-f streamhash` for deterministic, widely supported digests across FFmpeg builds. (Reserve `xxHash3-64` for fast post-verification HDD-to-HDD / bit-rot manifests.)

## 4. Three-Tier Verification Pipeline

### Tier 1 — Identity & Metadata Check (Seconds)
1. **Optical Volume Pre-Check:** Read the disc volume label (e.g., `Get-Volume` on Windows) and warn/confirm before proceeding if it does not match the target HDD folder name.
2. **Strict Metadata (Exact SHA-256 — `ERROR` on mismatch):**
   - `BDMV/index.bdmv`
   - `BDMV/CLIPINF/*.clpi`
   - Any difference here indicates a wrong disc, different authoring/release, or corrupted metadata.
3. **Patchable Metadata (Soft Check — `WARN / PATCHED_METADATA` on mismatch):**
   - `BDMV/MovieObject.bdmv`
   - `BDMV/PLAYLIST/*.mpls`
   - Historical decrypters (AnyDVD, Passkey, Xreveal) intentionally patch region/country codes (`jpn`/`US`) and zero out the 4-byte `UO_mask_table` in `AppInfoPlayList`.
   - Still verify **identical file size**; flag size mismatches as `ERROR`.

### Tier 2 — Structural & File Inventory Check (Milliseconds)
- Enumerate all `BDMV/STREAM/*.m2ts` files on both disc and HDD.
- **Case-Insensitive Pairing:** Normalize relative paths and filenames (`.m2ts`, `.clpi`, `.mpls`, `.bdmv`) to lowercase when matching disc entries against HDD entries so casing differences (e.g., `00000.M2TS` vs. `00000.m2ts`) are never flagged as missing files.
- Compare presence and exact byte length (`SizeMatch`).
- Bucket files by threshold (default **`10 MB`**):
  - `MAIN` (`>= 10 MB`): proceed to Tier 3.
  - `SMALL` (`< 10 MB`): log and verify `SizeMatch` only by default (toggleable if deep verification is requested).

### Tier 3 — Stream-Level Payload Hash (`-c copy -f streamhash`)
Invoke FFmpeg per `MAIN` file without re-encoding or decoding:

```text
ffmpeg -nostdin -v error -i <input.m2ts> -map 0 -c copy -f streamhash -hash sha256 -
```

- **Always pass `-nostdin`** (or close stdin immediately) so background subprocesses never block waiting on interactive input.
- **Fallback on Mismatch Only:** If a file reports a stream hash mismatch, optionally run a full decode check (`-f null -`) against the flagged source(s) to isolate whether the physical disc or the HDD copy is damaged.

## 5. `streamhash` v2 Parsing Contract
Parse stdout line-by-line (trim whitespace, skip blank lines):
Reference capture (`ffmpeg` n9.1, `STAR TREK TNG S2 D1` `00000.m2ts`, abridged; full fixture in `shared/src/jvmTest/resources/streamhash/`):

```text
#format: stream checksums
#version: 2
#hash: SHA256
#extradata 0,                             127, d7fb8dfc…b18d
#software: Lavf63.16.100
#tb 0: 1/90000
#media_type 0: video
#codec_id 0: h264
#dimensions 0: 1920x1080
#sar 0: 1/1
#tb 1: 1/90000
#media_type 1: audio
#codec_id 1: dts
#sample_rate 1: 48000
#channel_layout_name 1: 7.1
#stream#, size, hash
0,  5583436414, 316c9be4…7c1e
1,  1616519380, 9f6bf751…fdbc2
```

- **Global header lines:** `#<name>: <value>` for `format`, `version`, `hash`, `software`.
- **Per-stream header metadata (optional Tier 2 cross-check):** `#<name> <streamIdx>: <value>` for `tb`, `media_type`, `codec_id`, `dimensions`, `sar`, `sample_rate`, `channel_layout_name`.
- **Extradata lines:** `#extradata <streamIdx>, <size>, <hexHash>` (variable padding around commas) → key: `extradata:<streamIdx>`, value: `<size>:<hexHash.lowercase()>`.
- **Column header:** `#stream#, size, hash` (skipped; not metadata).
- **Stream digest lines:** `<streamIdx>, <size>, <hexHash>` (variable padding around commas) → key: `stream:<streamIdx>`, value: `<size>:<hexHash.lowercase()>`. Normalize to `StreamDigest(index, size, hash)`; `size` is a `Long` (main video streams exceed 2 GiB).
- **Validation (`PARSE_ERR`, never an exception or a silent skip):**
  - any non-`#` line that is not a valid digest line;
  - a malformed `#extradata` line (negative size, non-hex hash);
  - an index outside `Int` range or a size outside `Long` range;
  - a duplicate stream or extradata index;
  - a missing or non-`SHA256` `#hash` header (case-insensitive), so an unexpected algorithm can never skip validation or `MATCH`;
  - any digest that is not 64 hex chars;
  - `0` stream digest lines (`#extradata` alone never verifies a file).
- **Comparison rule:** Build the union of all keys from both sides; any missing key or differing value is a `MISMATCH`.

## 6. Performance, Concurrency & Lifecycle Rules
- **Producer-Consumer Pipeline (`Channel`):**
  - **Optical Producers:** Run one dedicated coroutine worker per optical drive. Each worker hashes `.m2ts` files sequentially from its own drive, pushes `(file, discHashResult)` into a Kotlin `Channel` (e.g., `Channel.UNLIMITED`), and immediately starts the next file without waiting on the HDD.
  - **Single HDD Consumer:** Run **one** consumer coroutine draining the `Channel` to execute HDD `streamhash` reads sequentially, compare against the disc result, and emit consolidated status updates to the UI (`StateFlow`). This keeps optical drives saturated while avoiding head-seeking/I/O thrashing on spinning storage.
  - **Clean Shutdown of `Channel`:** Once all optical producer workers finish their file lists (e.g., via `joinAll()`), explicitly call `channel.close()` so the HDD consumer exits cleanly instead of suspending indefinitely.
- **Retries on Read Failures:** Do not use exponential backoff for local drives. Use **1–2 small fixed retries** (e.g., 1–2 s pause) for transient read glitches before marking a file as failed and surfacing it for review / `-f null -` fallback.
- **Failures as Data, Not Exceptions:** Catch per-file errors (e.g., unreadable disc sectors, `IOException`, non-zero exit codes, `PARSE_ERR`) inside each optical worker and emit an error result downstream into the `Channel`. Never let a single bad file cancel the rest of the disc scan.
- **Subprocess Lifecycle & Cleanup:** Host long-running scans in an app-owned `CoroutineScope(SupervisorJob() + Dispatchers.IO)`. Consume `stdout` and `stderr` concurrently to avoid pipe deadlocks. Wrap every `ProcessBuilder` call in a `try / finally` block that invokes `process.destroyForcibly()` on cancellation or window `onCloseRequest` so no orphaned `ffmpeg` processes remain attached to the optical drive.
- **Non-Zero / Empty Output Handling:** Treat `0` parsed digest keys as `PARSE_ERR` (never as a match) and capture `stderr` for diagnostics.
- **Per-Disc Manifest Caching (No DB Required for V1):** After a disc passes verification, write a portable `verify_manifest.json` alongside the rip containing the volume label, FFmpeg version, timestamp, Tier 1 metadata statuses, and verified `streamhash` SHA-256 digests so future audits or bit-rot checks do not require re-reading the HDD unnecessarily.

## 7. Reference Benchmark (`STAR TREK TNG S2 D1`)
- **Tier 1:** 242 metadata files checked → 211 exact matches, 31 expected decrypter patches (`MovieObject.bdmv` + 30 `.mpls` files).
- **Tier 2/3:** 82 `.m2ts` files total (82/82 `SizeMatch=True`):
  - `MAIN` (≥10 MB): 24 files (`44,466.61 MB`), 24/24 `MATCH`, `3,018.1 s` sequential (`14.73 MB/s` overall; `6.18–17.69 MB/s` per file).
  - `SMALL` (<10 MB): 58 files (`80.49 MB`), 58/58 `SKIP_SMALL`.