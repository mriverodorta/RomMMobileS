package com.rommmobile.app

import com.rommmobile.app.core.storage.DirectFileGateway
import com.rommmobile.app.core.storage.StorageRoot
import com.rommmobile.app.feature.downloads.engine.Extractor
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class ZipExtractionTest {
    @get:Rule val temp = TemporaryFolder()

    private val members = linkedMapOf(
        "Disc 1.iso" to byteArrayOf(0, 1, 2, 3),
        "Disc 2.iso" to byteArrayOf(4, 5, 6),
        "Game.m3u" to "Disc 1.iso\nDisc 2.iso\n".toByteArray(),
    )

    @Test fun extractsStoredZip64EntriesWithDataDescriptors() = runTest {
        val archive = temp.newFile().apply { writeBytes(streamedArchive()) }
        val output = temp.newFolder()
        val extractor = Extractor(DirectFileGateway(StorageRoot.Direct(output.path)))

        val result = extractor.extractZip(archive, "xbox360", ".staging", { false }, {})

        assertEquals(members.keys.toList(), result.topLevelNames)
        assertEquals(members.values.sumOf { it.size.toLong() }, result.bytesWritten)
        members.forEach { (name, bytes) -> assertArrayEquals(bytes, output.resolve("xbox360/$name").readBytes()) }
        assertFalse(output.resolve("xbox360/.staging").exists())
    }

    @Test fun rejectsCorruptMemberWithoutPublishingPartialGame() = runTest {
        val archive = temp.newFile().apply { writeBytes(streamedArchive(corruptPlaylist = true)) }
        val output = temp.newFolder()
        val extractor = Extractor(DirectFileGateway(StorageRoot.Direct(output.path)))

        val failure = runCatching { extractor.extractZip(archive, "xbox360", ".staging", { false }, {}) }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertTrue(output.resolve("xbox360").list().orEmpty().isEmpty())
    }

    // Force ZIP64 metadata without allocating multi-gigabyte test files. The local header
    // defers the CRC to a descriptor, as in RomM's streamed multi-disc download.
    private fun streamedArchive(corruptPlaylist: Boolean = false): ByteArray {
        val local = ByteArrayOutputStream()
        val central = ByteArrayOutputStream()
        for ((name, data) in members) {
            val filename = name.toByteArray()
            val size = data.size.toLong()
            val crc = CRC32().apply { update(data) }.value
            val offset = local.size().toLong()
            val sizes = littleEndian(20) { putShort(1); putShort(16); putLong(size); putLong(size) }
            local.write(littleEndian(30) {
                putInt(0x04034b50); putShort(45); putShort(8); putShort(0)
                putInt(0); putInt(0); putInt(-1); putInt(-1)
                putShort(filename.size.toShort()); putShort(sizes.size.toShort())
            })
            local.write(filename)
            local.write(sizes)
            val content = if (corruptPlaylist && name.endsWith(".m3u")) ByteArray(data.size) else data
            local.write(content)
            local.write(littleEndian(24) { putInt(0x08074b50); putInt(crc.toInt()); putLong(size); putLong(size) })
            central.write(littleEndian(46) {
                putInt(0x02014b50); putShort(45); putShort(45); putShort(8); putShort(0)
                putInt(0); putInt(crc.toInt()); putInt(-1); putInt(-1)
                putShort(filename.size.toShort()); putShort(sizes.size.toShort()); putShort(0)
                putShort(0); putShort(0); putInt(0); putInt(offset.toInt())
            })
            central.write(filename)
            central.write(sizes)
        }
        val centralOffset = local.size()
        central.writeTo(local)
        local.write(littleEndian(22) {
            putInt(0x06054b50); putShort(0); putShort(0)
            putShort(members.size.toShort()); putShort(members.size.toShort())
            putInt(central.size()); putInt(centralOffset); putShort(0)
        })
        return local.toByteArray()
    }

    private fun littleEndian(size: Int, write: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(write).array()
}
