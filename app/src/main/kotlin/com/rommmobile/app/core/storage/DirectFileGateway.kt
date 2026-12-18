package com.rommmobile.app.core.storage

import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class DirectFileGateway(override val root: StorageRoot.Direct) : FileGateway {

    private val rootFile = File(root.path)

    private fun dir(relDir: String): File = if (relDir.isEmpty()) rootFile else File(rootFile, relDir)

    override fun exists(relDir: String, name: String): Boolean = File(dir(relDir), name).exists()

    override fun list(relDir: String): List<FileInfo> =
        dir(relDir).listFiles().orEmpty().filterNot { it.name.startsWith(".") }.map(::fileInfo)

    private fun fileInfo(file: File) =
        FileInfo(file.name, file.isDirectory, if (file.isDirectory) 0 else file.length(), file.lastModified())

    internal fun listSaveEntries(relDir: String): List<FileInfo>? =
        dir(relDir).listFiles()?.map { file ->
            check(!Files.isSymbolicLink(file.toPath())) { "Cannot sync a symbolic link." }
            fileInfo(file)
        }

    override fun ensureDir(relDir: String): Boolean {
        val d = dir(relDir)
        return d.isDirectory || d.mkdirs()
    }

    override fun openInput(relDir: String, name: String) =
        File(dir(relDir), name).takeIf { it.isFile }?.inputStream()

    override fun openOutput(relDir: String, name: String): OutputStream {
        ensureDir(relDir)
        return FileOutputStream(File(dir(relDir), name))
    }

    private fun publish(src: File, dst: File): Boolean {
        // File.renameTo cannot replace an existing file on all filesystems.
        if (src.renameTo(dst)) return true
        if (!dst.isFile) return false
        return try {
            Files.move(src.toPath(), dst.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            true
        } catch (_: java.io.IOException) { false }
    }

    override fun moveIn(src: File, relDir: String, name: String): Boolean {
        if (!ensureDir(relDir)) return false
        val dst = File(dir(relDir), name)
        val expected = src.length()
        // Android rename replaces a file atomically. Keep the existing copy intact until
        // the replacement is ready, including when a cross-volume copy runs out of space.
        if (dst.isDirectory) return false
        if (publish(src, dst)) return dst.length() == expected
        // Different volume (cache on internal, ROMs on SD): stream copy, fsync, verify, delete.
        // Hidden temp name: a frontend scanning mid-copy must not pick the partial file up.
        val tmp = File.createTempFile(".romm-", ".rommpart", dir(relDir))
        try {
            src.inputStream().use { input ->
                FileOutputStream(tmp).use { out ->
                    input.copyTo(out, 1 shl 18)
                    out.fd.sync()
                }
            }
            if (tmp.length() != expected) { tmp.delete(); return false }
            if (!publish(tmp, dst)) { tmp.delete(); return false }
            if (dst.length() != expected) return false
            src.delete()
            return true
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    override fun delete(relDir: String, name: String): Boolean {
        val f = File(dir(relDir), name)
        return if (f.isDirectory) f.deleteRecursively() else f.delete()
    }

    override fun moveWithin(fromRelDir: String, name: String, toRelDir: String): Boolean {
        if (!ensureDir(toRelDir)) return false
        val src = File(dir(fromRelDir), name)
        val dst = File(dir(toRelDir), name)
        return runCatching { Files.move(src.toPath(), dst.toPath()) }.isSuccess
    }

    override fun replaceWithin(fromRelDir: String, name: String, toRelDir: String): Boolean {
        val src = File(dir(fromRelDir), name)
        val dst = File(dir(toRelDir), name)
        return src.isFile && dst.isFile && moveIn(src, toRelDir, name)
    }

    override fun sizeOf(relDir: String, name: String): Long = File(dir(relDir), name).let { if (it.exists()) it.length() else -1L }

    override fun freeSpaceBytes(): Long = runCatching {
        val probe = generateSequence(rootFile) { it.parentFile }.firstOrNull { it.exists() } ?: return -1L
        StatFs(probe.absolutePath).availableBytes
    }.getOrDefault(-1L)

    override fun displayPath(relDir: String): String = dir(relDir).absolutePath

    override fun isWritable(): Boolean {
        if (!rootFile.isDirectory && !rootFile.mkdirs()) return false
        val probe = File(rootFile, ".romm_write_test")
        return try {
            probe.writeText("ok"); probe.delete()
        } catch (_: Throwable) { false }
    }
}
