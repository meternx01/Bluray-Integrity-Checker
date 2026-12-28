package com.kd5kma.blurayintegritychecker.verify

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** 10 MiB: `.m2ts` files below this are size-checked only unless deep scan is on. */
const val SMALL_FILE_THRESHOLD = 10L * 1024 * 1024

enum class Bucket { MAIN, SMALL }

fun bucketOf(size: Long, threshold: Long = SMALL_FILE_THRESHOLD): Bucket =
    if (size >= threshold) Bucket.MAIN else Bucket.SMALL

enum class FileKind { STRICT_METADATA, PATCHABLE_METADATA, STREAM }

enum class FileStatus { MATCH, PATCHED_METADATA, MISMATCH, SKIP_SMALL, PARSE_ERR, IO_ERR }

/** Classifies a normalized key by its last segments; `null` = not verified in V1 (META, JAR, SSIF, ...). */
fun classify(key: String): FileKind? {
    val segments = key.lowercase().split('/')
    val name = segments.last()
    val dir = segments.getOrNull(segments.size - 2)
    return when {
        name == "index.bdmv" -> FileKind.STRICT_METADATA
        name == "movieobject.bdmv" -> FileKind.PATCHABLE_METADATA
        dir == "clipinf" && name.endsWith(".clpi") -> FileKind.STRICT_METADATA
        dir == "playlist" && name.endsWith(".mpls") -> FileKind.PATCHABLE_METADATA
        dir == "stream" && name.endsWith(".m2ts") -> FileKind.STREAM
        else -> null
    }
}

/** `/`-joined, lowercased path relative to the rip/disc root, e.g. `bdmv/stream/00000.m2ts`. */
fun normalizeKey(root: Path, file: Path): String = root.relativize(file).joinToString("/").lowercase()

data class InventoryEntry(val path: Path, val size: Long, val kind: FileKind)

sealed interface Inventory {
    data class Ok(val files: Map<String, InventoryEntry>) : Inventory
    data class Error(val reason: String) : Inventory
}

/** Lists the classified files under [root]'s `BDMV` directory (matched case-insensitively), keyed by [normalizeKey]. */
fun inventory(root: Path): Inventory {
    if (!Files.isDirectory(root)) return Inventory.Error("not a directory: $root")
    return try {
        val bdmv = Files.list(root).use { children ->
            children.filter { Files.isDirectory(it) && it.fileName.toString().equals("bdmv", ignoreCase = true) }.toList()
        }
        if (bdmv.size != 1) return Inventory.Error("expected one BDMV directory in $root, found ${bdmv.size}")
        val files = mutableMapOf<String, InventoryEntry>()
        Files.walk(bdmv.single()).use { paths ->
            for (path in paths.iterator()) {
                if (!Files.isRegularFile(path)) continue
                val key = normalizeKey(root, path)
                val kind = classify(key) ?: continue
                // Only possible on a case-sensitive filesystem; pairing would otherwise silently drop one.
                if (files.put(key, InventoryEntry(path, Files.size(path), kind)) != null) {
                    return Inventory.Error("two files differ only by case: $key")
                }
            }
        }
        Inventory.Ok(files)
    } catch (e: IOException) {
        Inventory.Error("cannot list $root: ${e.message}")
    } catch (e: UncheckedIOException) {
        Inventory.Error("cannot list $root: ${e.cause?.message}")
    }
}

data class Paired(val key: String, val disc: InventoryEntry?, val hdd: InventoryEntry?)

/** Sorted union of keys; a `null` side means the file is missing there. */
fun pairByKey(disc: Map<String, InventoryEntry>, hdd: Map<String, InventoryEntry>): List<Paired> =
    (disc.keys + hdd.keys).sorted().map { Paired(it, disc[it], hdd[it]) }

/** Tier 1: size must always match; only patchable files may differ in content (decrypter patches). */
fun classifyMetadata(kind: FileKind, discSize: Long, hddSize: Long, discSha: String, hddSha: String): FileStatus =
    when {
        discSize != hddSize -> FileStatus.MISMATCH
        discSha == hddSha -> FileStatus.MATCH
        kind == FileKind.PATCHABLE_METADATA -> FileStatus.PATCHED_METADATA
        else -> FileStatus.MISMATCH
    }

/** Lowercase hex SHA-256 of the whole file. */
fun sha256(path: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buf = ByteArray(64 shl 10)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
    }
    return HexFormat.of().formatHex(md.digest())
}
