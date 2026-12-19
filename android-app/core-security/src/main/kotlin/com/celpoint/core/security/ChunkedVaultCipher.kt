package com.celpoint.core.security

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class VaultSizeLimitExceededException(message: String) : RuntimeException(message)

object ChunkedVaultCipher {
    val MAGIC = byteArrayOf('C'.code.toByte(), 'P'.code.toByte(), 'V'.code.toByte(), '2'.code.toByte())
    const val VERSION: Byte = 1
    const val DEFAULT_CHUNK_SIZE = 65_536
    const val IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val HEADER_SIZE = 29 // 4 (magic) + 1 (version) + 4 (chunkSize) + 12 (baseIv) + 8 (plaintextLength)

    private val random = SecureRandom()

    fun expectedDiskSize(plaintextLength: Long, chunkSize: Int = DEFAULT_CHUNK_SIZE): Long {
        require(plaintextLength in 0L..(Long.MAX_VALUE / 2L)) { "plaintextLength out of bounds" }
        require(chunkSize > 0) { "chunkSize must be positive" }
        val numChunks = if (plaintextLength == 0L) 1L else (plaintextLength + chunkSize - 1L) / chunkSize
        return HEADER_SIZE.toLong() + plaintextLength + numChunks * GCM_TAG_BYTES.toLong()
    }

    fun encryptStream(
        input: InputStream,
        destFile: File,
        key: SecretKey,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        maxPlaintextBytes: Long = Long.MAX_VALUE
    ): Long {
        require(chunkSize > 0) { "chunkSize must be positive" }
        require(maxPlaintextBytes >= 0L) { "maxPlaintextBytes must be non-negative" }
        destFile.parentFile?.let { if (!it.exists()) it.mkdirs() }

        val baseIv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        RandomAccessFile(destFile, "rw").use { raf ->
            raf.setLength(0L)
            // Write placeholder header; plaintextLength at offset 21 will be backfilled at the end.
            raf.write(encodeHeader(chunkSize, baseIv, 0L))

            val chunkBuf = ByteArray(chunkSize)
            var currentLen = readFullyUpTo(input, chunkBuf, 0, chunkSize)
            var nextByte = if (currentLen == chunkSize) input.read() else -1
            var chunkIndex = 0L
            var totalPlaintext = 0L

            if (currentLen == 0) {
                // Empty file still gets chunk 0 authenticated tag
                val iv = deriveChunkIv(baseIv, 0L)
                val aad = encodeChunkAad(chunkSize, 0L, isFinal = true)
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad)
                val encrypted = cipher.doFinal(chunkBuf, 0, 0)
                raf.write(encrypted)
            } else {
                while (true) {
                    if (totalPlaintext + currentLen.toLong() > maxPlaintextBytes) {
                        throw VaultSizeLimitExceededException(
                            "Limite maximo de envio excedido ($maxPlaintextBytes bytes)."
                        )
                    }
                    val isFinal = (nextByte == -1)
                    val iv = deriveChunkIv(baseIv, chunkIndex)
                    val aad = encodeChunkAad(chunkSize, chunkIndex, isFinal)
                    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                    cipher.updateAAD(aad)
                    val encrypted = cipher.doFinal(chunkBuf, 0, currentLen)
                    raf.write(encrypted)
                    totalPlaintext += currentLen.toLong()

                    if (isFinal) break

                    chunkBuf[0] = nextByte.toByte()
                    val rest = readFullyUpTo(input, chunkBuf, 1, chunkSize - 1)
                    currentLen = 1 + rest
                    nextByte = if (currentLen == chunkSize) input.read() else -1
                    chunkIndex++
                }
            }

            raf.seek(21L)
            val lenBuf = ByteBuffer.allocate(8).putLong(totalPlaintext).array()
            raf.write(lenBuf)
            raf.fd.sync()
            return totalPlaintext
        }
    }

    fun readPlaintextLength(file: File): Long {
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            val header = readAndValidateHeader(channel)
            return header.plaintextLength
        }
    }

    fun decryptRange(
        file: File,
        key: SecretKey,
        start: Long,
        endInclusive: Long,
        output: OutputStream
    ): Long {
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            val header = readAndValidateHeader(channel)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")

            if (header.plaintextLength == 0L) {
                // Verify chunk 0 tag even for 0-byte files
                channel.position(HEADER_SIZE.toLong())
                val encBytes = readExact(channel, GCM_TAG_BYTES)
                val iv = deriveChunkIv(header.baseIv, 0L)
                val aad = encodeChunkAad(header.chunkSize, 0L, isFinal = true)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad)
                cipher.doFinal(encBytes)
                return 0L
            }

            require(start >= 0L && start <= endInclusive && endInclusive < header.plaintextLength) {
                "Invalid byte range $start..$endInclusive for plaintextLength=${header.plaintextLength}"
            }

            val chunkSizeLong = header.chunkSize.toLong()
            val numChunks = (header.plaintextLength + chunkSizeLong - 1L) / chunkSizeLong
            val firstChunk = start / chunkSizeLong
            val lastChunk = endInclusive / chunkSizeLong
            val encChunkStride = chunkSizeLong + GCM_TAG_BYTES.toLong()

            channel.position(HEADER_SIZE.toLong() + firstChunk * encChunkStride)

            var bytesWritten = 0L
            for (chunkIdx in firstChunk..lastChunk) {
                val isFinal = (chunkIdx == numChunks - 1L)
                val expectedPlainLen = if (isFinal) {
                    (header.plaintextLength - chunkIdx * chunkSizeLong).toInt()
                } else {
                    header.chunkSize
                }
                val encBytes = readExact(channel, expectedPlainLen + GCM_TAG_BYTES)
                val iv = deriveChunkIv(header.baseIv, chunkIdx)
                val aad = encodeChunkAad(header.chunkSize, chunkIdx, isFinal)

                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad)
                val plain = cipher.doFinal(encBytes)

                val chunkStartOffset = chunkIdx * chunkSizeLong
                val sliceStart = if (chunkIdx == firstChunk) (start - chunkStartOffset).toInt() else 0
                val sliceEnd = if (chunkIdx == lastChunk) {
                    (endInclusive - chunkStartOffset + 1L).toInt()
                } else {
                    plain.size
                }
                val count = sliceEnd - sliceStart
                if (count > 0) {
                    output.write(plain, sliceStart, count)
                    bytesWritten += count.toLong()
                }
            }
            return bytesWritten
        }
    }

    fun decryptToBytes(file: File, key: SecretKey): ByteArray {
        val len = readPlaintextLength(file)
        if (len == 0L) {
            decryptRange(file, key, 0L, 0L, ByteArrayOutputStream())
            return ByteArray(0)
        }
        require(len <= 64L * 1024L * 1024L) { "Arquivo grande demais para buffering em RAM ($len bytes)." }
        val out = ByteArrayOutputStream(len.toInt())
        decryptRange(file, key, 0L, len - 1L, out)
        return out.toByteArray()
    }

    private data class ParsedHeader(
        val chunkSize: Int,
        val baseIv: ByteArray,
        val plaintextLength: Long
    )

    private fun readAndValidateHeader(channel: FileChannel): ParsedHeader {
        val diskSize = channel.size()
        if (diskSize < HEADER_SIZE.toLong() + GCM_TAG_BYTES.toLong()) {
            throw SecurityException("Arquivo cifrado truncado ou invalido.")
        }
        channel.position(0L)
        val hdr = readExact(channel, HEADER_SIZE)
        val buf = ByteBuffer.wrap(hdr)

        val magic = ByteArray(4).also { buf.get(it) }
        if (!magic.contentEquals(MAGIC)) {
            throw SecurityException("Cabecalho magico CPV2 invalido.")
        }
        val version = buf.get()
        if (version != VERSION) {
            throw SecurityException("Versao de cofre nao suportada: $version")
        }
        val chunkSize = buf.int
        if (chunkSize <= 0 || chunkSize > 16 * 1024 * 1024) {
            throw SecurityException("Tamanho de chunk invalido: $chunkSize")
        }
        val baseIv = ByteArray(IV_BYTES).also { buf.get(it) }
        val plaintextLength = buf.long
        if (plaintextLength < 0L) {
            throw SecurityException("Comprimento invalido no cabecalho: $plaintextLength")
        }
        val expectedDisk = expectedDiskSize(plaintextLength, chunkSize)
        if (diskSize != expectedDisk) {
            throw SecurityException(
                "Tamanho em disco inconsistente (esperado $expectedDisk, encontrado $diskSize)."
            )
        }
        return ParsedHeader(chunkSize, baseIv, plaintextLength)
    }

    private fun encodeHeader(chunkSize: Int, baseIv: ByteArray, plaintextLength: Long): ByteArray {
        return ByteBuffer.allocate(HEADER_SIZE)
            .put(MAGIC)
            .put(VERSION)
            .putInt(chunkSize)
            .put(baseIv)
            .putLong(plaintextLength)
            .array()
    }

    private fun encodeChunkAad(chunkSize: Int, chunkIndex: Long, isFinal: Boolean): ByteArray {
        return ByteBuffer.allocate(18)
            .put(MAGIC)
            .put(VERSION)
            .putInt(chunkSize)
            .putLong(chunkIndex)
            .put(if (isFinal) 1.toByte() else 0.toByte())
            .array()
    }

    private fun deriveChunkIv(baseIv: ByteArray, chunkIndex: Long): ByteArray {
        val iv = baseIv.copyOf()
        val idxBytes = ByteBuffer.allocate(8).putLong(chunkIndex).array()
        for (i in 0 until 8) {
            iv[4 + i] = (iv[4 + i].toInt() xor idxBytes[i].toInt()).toByte()
        }
        return iv
    }

    private fun readFullyUpTo(input: InputStream, dst: ByteArray, offset: Int, maxLen: Int): Int {
        var total = 0
        while (total < maxLen) {
            val read = input.read(dst, offset + total, maxLen - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    private fun readExact(channel: FileChannel, length: Int): ByteArray {
        val buf = ByteBuffer.allocate(length)
        while (buf.hasRemaining()) {
            val read = channel.read(buf)
            if (read == -1) {
                throw SecurityException("Fim inesperado ao ler arquivo cifrado.")
            }
        }
        return buf.array()
    }
}
