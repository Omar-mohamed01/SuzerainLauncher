package com.suzerain.arabiclauncher

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry

/**
 * كاتب APK بالبث المباشر (Streaming) مع محاذاة ZIP_STORED على حدود 4 بايت و4096 بايت
 * قبل تمرير الملف إلى ApkSigner (مطلوب لأندرويد 11+).
 */
class AlignedApkWriter(outputFile: File) : AutoCloseable {

    private val rawOut = BufferedOutputStream(FileOutputStream(outputFile), 64 * 1024)
    private var offset: Long = 0L
    private val centralDirectory = mutableListOf<CentralEntry>()

    private data class CentralEntry(
        val nameBytes: ByteArray,
        val method: Int,
        val crc: Long,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
        val extra: ByteArray
    )

    fun writeEntryFromStream(
        name: String,
        method: Int,
        input: InputStream
    ) {
        val rawBytes = input.readBytes()
        writeEntryBytes(name, method, rawBytes)
    }

    fun writeEntryBytes(
        name: String,
        method: Int,
        uncompressedBytes: ByteArray
    ) {
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        val crc32 = CRC32().apply { update(uncompressedBytes) }.value
        val uncompressedSize = uncompressedBytes.size.toLong()

        val payloadBytes: ByteArray
        val actualMethod: Int

        if (method == ZipEntry.STORED) {
            actualMethod = ZipEntry.STORED
            payloadBytes = uncompressedBytes
        } else {
            actualMethod = ZipEntry.DEFLATED
            val baos = ByteArrayOutputStream(uncompressedBytes.size / 2 + 64)
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            DeflaterOutputStream(baos, deflater).use { it.write(uncompressedBytes) }
            deflater.end()
            payloadBytes = baos.toByteArray()
        }

        val compressedSize = payloadBytes.size.toLong()

        // حساب المحاذاة للملفات غير المضغوطة (ZIP_STORED)
        val alignment = when {
            actualMethod != ZipEntry.STORED -> 1L
            name.endsWith(".so") -> 4096L
            else -> 4L
        }

        val baseHeaderSize = 30L + nameBytes.size
        val dataStartWithoutExtra = offset + baseHeaderSize
        val padding = if (alignment > 1L) {
            ((alignment - (dataStartWithoutExtra % alignment)) % alignment).toInt()
        } else {
            0
        }
        val extra = ByteArray(padding)

        val localHeaderOffset = offset
        val lfh = ByteBuffer.allocate(30 + nameBytes.size + extra.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(0x04034b50) // Local file header signature
                putShort(20) // Version needed
                putShort(0x0800.toShort()) // UTF-8 flag
                putShort(actualMethod.toShort())
                putShort(0) // mod time
                putShort(0) // mod date
                putInt(crc32.toInt())
                putInt(compressedSize.toInt())
                putInt(uncompressedSize.toInt())
                putShort(nameBytes.size.toShort())
                putShort(extra.size.toShort())
                put(nameBytes)
                put(extra)
            }.array()

        rawOut.write(lfh)
        rawOut.write(payloadBytes)
        offset += lfh.size + payloadBytes.size

        centralDirectory.add(
            CentralEntry(
                nameBytes = nameBytes,
                method = actualMethod,
                crc = crc32,
                compressedSize = compressedSize,
                uncompressedSize = uncompressedSize,
                localHeaderOffset = localHeaderOffset,
                extra = ByteArray(0)
            )
        )
    }

    override fun close() {
        val cdOffset = offset
        var cdSize = 0L

        for (entry in centralDirectory) {
            val cdfh = ByteBuffer.allocate(46 + entry.nameBytes.size + entry.extra.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .apply {
                    putInt(0x02014b50) // Central directory signature
                    putShort(20) // Version made by
                    putShort(20) // Version needed
                    putShort(0x0800.toShort()) // UTF-8
                    putShort(entry.method.toShort())
                    putShort(0)
                    putShort(0)
                    putInt(entry.crc.toInt())
                    putInt(entry.compressedSize.toInt())
                    putInt(entry.uncompressedSize.toInt())
                    putShort(entry.nameBytes.size.toShort())
                    putShort(entry.extra.size.toShort())
                    putShort(0) // comment length
                    putShort(0) // disk number
                    putShort(0) // internal attrs
                    putInt(0) // external attrs
                    putInt(entry.localHeaderOffset.toInt())
                    put(entry.nameBytes)
                    put(entry.extra)
                }.array()
            rawOut.write(cdfh)
            cdSize += cdfh.size
        }

        val eocd = ByteBuffer.allocate(22)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                putInt(0x06054b50) // End of central directory signature
                putShort(0)
                putShort(0)
                putShort(centralDirectory.size.toShort())
                putShort(centralDirectory.size.toShort())
                putInt(cdSize.toInt())
                putInt(cdOffset.toInt())
                putShort(0)
            }.array()

        rawOut.write(eocd)
        rawOut.flush()
        rawOut.close()
    }
}
