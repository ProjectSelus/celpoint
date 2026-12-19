package com.celpoint.core.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

class ChunkedVaultCipherTest {

    private fun randomKey(): SecretKeySpec {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return SecretKeySpec(bytes, "AES")
    }

    @Test
    fun roundtripZeroSmallExactBoundaryAndMultiChunkFiles() {
        val key = randomKey()
        val tempDir = Files.createTempDirectory("cpv-roundtrip").toFile()
        try {
            val sizes = listOf(0, 100, ChunkedVaultCipher.DEFAULT_CHUNK_SIZE, 200_000)
            for (size in sizes) {
                val plain = ByteArray(size).also { SecureRandom().nextBytes(it) }
                val encFile = File(tempDir, "file_$size.cpv")

                val written = ChunkedVaultCipher.encryptStream(ByteArrayInputStream(plain), encFile, key)
                assertEquals(size.toLong(), written)
                assertEquals(size.toLong(), ChunkedVaultCipher.readPlaintextLength(encFile))
                assertEquals(ChunkedVaultCipher.expectedDiskSize(size.toLong()), encFile.length())

                val decrypted = ChunkedVaultCipher.decryptToBytes(encFile, key)
                assertArrayEquals("Mismatch for size=$size", plain, decrypted)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun decryptRangeCrossesChunkBoundariesAccurately() {
        val key = randomKey()
        val tempDir = Files.createTempDirectory("cpv-range").toFile()
        try {
            val plain = ByteArray(200_000) { idx -> (idx % 251).toByte() }
            val encFile = File(tempDir, "video.cpv")
            ChunkedVaultCipher.encryptStream(ByteArrayInputStream(plain), encFile, key)

            // Range crossing chunk 0 -> chunk 1 -> chunk 2
            val start = 60_000L
            val end = 135_000L
            val out = ByteArrayOutputStream()
            val count = ChunkedVaultCipher.decryptRange(encFile, key, start, end, out)

            assertEquals(end - start + 1L, count)
            assertArrayEquals(plain.copyOfRange(start.toInt(), end.toInt() + 1), out.toByteArray())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun rejectsCiphertextFlipHeaderLengthTamperTruncationAndChunkSwap() {
        val key = randomKey()
        val tempDir = Files.createTempDirectory("cpv-tamper").toFile()
        try {
            val plain = ByteArray(150_000) { it.toByte() }
            val original = File(tempDir, "orig.cpv")
            ChunkedVaultCipher.encryptStream(ByteArrayInputStream(plain), original, key)

            // (a) Flip 1 ciphertext byte
            val flipped = File(tempDir, "flipped.cpv").apply { original.copyTo(this, overwrite = true) }
            RandomAccessFile(flipped, "rw").use { raf ->
                raf.seek(50L)
                val b = raf.readByte().toInt()
                raf.seek(50L)
                raf.writeByte(b xor 0xFF)
            }
            assertThrowsSecurity { ChunkedVaultCipher.decryptToBytes(flipped, key) }

            // (b) Alter plaintextLength in header
            val badLen = File(tempDir, "badlen.cpv").apply { original.copyTo(this, overwrite = true) }
            RandomAccessFile(badLen, "rw").use { raf ->
                raf.seek(21L)
                raf.write(ByteBuffer.allocate(8).putLong(149_999L).array())
            }
            assertThrowsSecurity { ChunkedVaultCipher.decryptToBytes(badLen, key) }

            // (c) Truncate last chunk
            val truncated = File(tempDir, "trunc.cpv").apply { original.copyTo(this, overwrite = true) }
            RandomAccessFile(truncated, "rw").use { raf ->
                raf.setLength(ChunkedVaultCipher.HEADER_SIZE.toLong() + ChunkedVaultCipher.DEFAULT_CHUNK_SIZE + 16L)
            }
            assertThrowsSecurity { ChunkedVaultCipher.decryptToBytes(truncated, key) }

            // (d) Swap chunk 0 and chunk 1
            val swapped = File(tempDir, "swapped.cpv").apply { original.copyTo(this, overwrite = true) }
            val stride = ChunkedVaultCipher.DEFAULT_CHUNK_SIZE + ChunkedVaultCipher.GCM_TAG_BYTES
            RandomAccessFile(swapped, "rw").use { raf ->
                val c0 = ByteArray(stride)
                val c1 = ByteArray(stride)
                raf.seek(ChunkedVaultCipher.HEADER_SIZE.toLong())
                raf.readFully(c0)
                raf.readFully(c1)
                raf.seek(ChunkedVaultCipher.HEADER_SIZE.toLong())
                raf.write(c1)
                raf.write(c0)
            }
            assertThrowsSecurity { ChunkedVaultCipher.decryptToBytes(swapped, key) }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vaultKeyManagerUnlocksAndLocksCleanly() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val mgr = VaultKeyManager(salt)
        assertFalse(mgr.isUnlocked())
        mgr.unlockWithPassword("SenhaCofre123", iterations = 10_000)
        assertTrue(mgr.isUnlocked())
        mgr.requireKey()
        mgr.lock()
        assertFalse(mgr.isUnlocked())
    }

    @Test
    fun encryptStreamAbortsImmediatelyWhenMaxPlaintextBytesExceeded() {
        val key = randomKey()
        val tempDir = Files.createTempDirectory("cpv-limit").toFile()
        try {
            val payload = ByteArray(150_000) { 0x42 }
            val outFile = File(tempDir, "limited.cpv")
            var threw = false
            try {
                ChunkedVaultCipher.encryptStream(
                    input = ByteArrayInputStream(payload),
                    destFile = outFile,
                    key = key,
                    maxPlaintextBytes = 100_000L
                )
            } catch (_: VaultSizeLimitExceededException) {
                threw = true
            }
            assertTrue("Expected VaultSizeLimitExceededException", threw)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: GeneralSecurityException) {
            threw = true
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected security/AEAD exception on tampered file", threw)
    }
}
