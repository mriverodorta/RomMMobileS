package com.rommmobile.app.feature.downloads.engine

import com.rommmobile.app.core.storage.FileGateway
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import kotlin.coroutines.coroutineContext

/**
 * Streams archive members straight into the destination gateway. Nothing is buffered in
 * memory (romm-mobile crashed on large zips exactly because it did) and nested folders
 * are preserved. Entries are written under a hidden staging folder first and moved into
 * place only when every member succeeded, so a frontend scanning mid-way sees nothing.
 */
class Extractor(private val gateway: FileGateway, private val approvedNames: List<String>? = null) {

    data class Result(val topLevelNames: List<String>, val bytesWritten: Long)

    /** Raised when [abort] asks the extraction to stop; the staging folder is removed first. */
    class Aborted : java.io.IOException("extraction aborted")
    class Conflict : java.io.IOException("archive destinations changed")

    /** [onProgress] estimates compressed member bytes processed. */
    suspend fun extractZip(archive: File, relDir: String, stagingName: String, abort: () -> Boolean, onProgress: (Long) -> Unit): Result {
        val staging = joinRel(relDir, stagingName)
        if (!gateway.ensureDir(staging)) throw IOException("cannot create $staging")
        val top = LinkedHashSet<String>()
        val files = LinkedHashMap<String, Long>()
        try {
            // RomM can stream STORED ZIP64 entries with trailing data descriptors. A
            // local-header reader cannot delimit these entries on Android. The central
            // directory already contains the sizes, offsets and checksums for each file.
            ZipFile.builder().setFile(archive).get().use { zip ->
                var compressed = 0L
                for (entry in zip.entriesInPhysicalOrder) {
                    coroutineContext.ensureActive()
                    if (abort()) throw Aborted()
                    val name = sanitize(entry.name) ?: continue
                    top += name.substringBefore('/')
                    if (entry.isDirectory) {
                        if (!gateway.ensureDir(joinRel(staging, name.trimEnd('/')))) {
                            throw IOException("cannot create archive directory $name")
                        }
                        continue
                    }
                    if (files.containsKey(name) || !zip.canReadEntryData(entry) || entry.size < 0 || entry.crc < 0) {
                        throw IOException("invalid or unsupported ZIP entry: $name")
                    }
                    val checksum = CRC32()
                    val written = CheckedInputStream(zip.getInputStream(entry), checksum).buffered(1 shl 18).use { input ->
                        writeMember(staging, name, input, abort) { bytes ->
                            val fraction = bytes.toDouble() / entry.size.coerceAtLeast(1)
                            onProgress(compressed + (entry.compressedSize * fraction).toLong())
                        }
                    }
                    if (written != entry.size || checksum.value != entry.crc) {
                        throw IOException("ZIP member failed size or checksum verification: $name")
                    }
                    files[name] = written
                    compressed += entry.compressedSize
                }
            }
            if (files.isEmpty()) throw IOException("ZIP contains no extractable files")
            verifySizes(staging, files)
            return finish(relDir, staging, top.toList(), files.values.sum(), files)
        } catch (t: Throwable) {
            runCatching { gateway.delete(relDir, stagingName) }
            throw t
        }
    }

    suspend fun extract7z(archive: File, relDir: String, stagingName: String, abort: () -> Boolean, onProgress: (Long) -> Unit): Result {
        val staging = joinRel(relDir, stagingName)
        if (!gateway.ensureDir(staging)) throw IOException("cannot create $staging")
        val top = LinkedHashSet<String>()
        var written = 0L
        try {
            SevenZFile.builder().setFile(archive).get().use { sz ->
                while (true) {
                    coroutineContext.ensureActive()
                    if (abort()) throw Aborted()
                    val entry = sz.nextEntry ?: break
                    val name = sanitize(entry.name) ?: continue
                    if (entry.isDirectory) { gateway.ensureDir(joinRel(staging, name)); top += name.substringBefore('/'); continue }
                    top += name.substringBefore('/')
                    val memberStream = sz.getInputStream(entry)
                    // Solid 7z archives give no per-byte position: report uncompressed bytes written so far.
                    written += writeMember(staging, name, memberStream, abort) { onProgress(written + it) }
                }
            }
            return finish(relDir, staging, top.toList(), written)
        } catch (t: Throwable) {
            runCatching { gateway.delete(relDir, stagingName) }
            throw t
        }
    }

    private suspend fun writeMember(staging: String, name: String, input: InputStream, abort: () -> Boolean, tick: (Long) -> Unit): Long {
        val parent = name.substringBeforeLast('/', "")
        val file = name.substringAfterLast('/')
        val dir = joinRel(staging, parent)
        if (parent.isNotEmpty()) gateway.ensureDir(dir)
        var total = 0L
        gateway.openOutput(dir, file).use { out ->
            val buf = ByteArray(1 shl 18)
            var lastTick = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                if (total - lastTick > (1L shl 20)) {
                    lastTick = total
                    coroutineContext.ensureActive()
                    if (abort()) throw Aborted()
                    tick(total)
                }
            }
            out.flush()
        }
        return total
    }

    /**
     * Roll back newly created files on failure. During a replacement, successfully
     * moved files are the only remaining copies and must not be deleted.
     */
    private fun finish(relDir: String, staging: String, top: List<String>, written: Long, files: Map<String, Long> = emptyMap()): Result =
        synchronized(publishLock) {
        if (approvedNames != null) {
            if (top.sorted() != approvedNames || gateway.list(staging).any { it.isDirectory }) throw Conflict()
            if (gateway.list(relDir).any { it.isDirectory && it.name in top }) throw Conflict()
        }
        if (top.any { gateway.exists(relDir, it) != (approvedNames != null) }) throw Conflict()
        val stagingName = staging.substringAfterLast('/')
        val moved = ArrayList<String>(top.size)
        try {
            for (name in top) {
                val published = if (approvedNames == null) gateway.moveWithin(staging, name, relDir)
                    else gateway.replaceWithin(staging, name, relDir)
                if (!published) throw IOException("cannot move $name into place")
                moved += name
            }
            verifySizes(relDir, files)
        } catch (failure: Exception) {
            if (approvedNames == null) moved.forEach { runCatching { gateway.delete(relDir, it) } }
            throw failure
        }
        gateway.delete(relDir, stagingName)
        Result(top, written)
    }

    private fun verifySizes(root: String, files: Map<String, Long>) {
        for ((path, expected) in files) {
            val dir = joinRel(root, path.substringBeforeLast('/', ""))
            if (gateway.sizeOf(dir, path.substringAfterLast('/')) != expected) {
                throw IOException("extracted file size mismatch: $path")
            }
        }
    }

    private fun sanitize(raw: String): String? {
        val n = raw.replace('\\', '/').trimStart('/')
        if (n.isEmpty() || n.startsWith("__MACOSX/") || n.split('/').any { it == ".." || it == "." } ) return null
        if (n.substringAfterLast('/') == ".DS_Store" || n.substringAfterLast('/').startsWith("._")) return null
        return n
    }

    private fun joinRel(a: String, b: String): String = when {
        a.isEmpty() -> b
        b.isEmpty() -> a
        else -> "$a/$b"
    }

    companion object {
        private val publishLock = Any()
        fun isZip(name: String) = name.endsWith(".zip", ignoreCase = true)
        fun is7z(name: String) = name.endsWith(".7z", ignoreCase = true)
    }
}
