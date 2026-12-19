package com.celpoint.feature.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class H264PreBufferRingTest {
    @Test
    fun snapshotStartsAtOldestIdrWithinWindowAndRespectsByteCap() {
        val ring = H264PreBufferRing(maxDurationUs = 4_000_000L, maxBytes = 1024)
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)
        ring.updateConfig(sps, pps)

        // P-frame antes de qualquer IDR
        ring.push(ByteArray(100) { 0x41 }, ptsUs = 1_000_000L, isKeyFrame = false)
        assertTrue(ring.snapshotFromKeyFrame().samples.isEmpty())

        // IDR no t=2s + P-frames em 3s e 4s
        ring.push(ByteArray(100) { 0x65 }, ptsUs = 2_000_000L, isKeyFrame = true)
        ring.push(ByteArray(100) { 0x41 }, ptsUs = 3_000_000L, isKeyFrame = false)
        ring.push(ByteArray(100) { 0x41 }, ptsUs = 4_000_000L, isKeyFrame = false)

        val snap = ring.snapshotFromKeyFrame()
        assertArrayEquals(sps, snap.sps)
        assertArrayEquals(pps, snap.pps)
        assertEquals(3, snap.samples.size)
        assertTrue(snap.samples.first().isKeyFrame)

        // Enche ate ultrapassar limite de bytes (1024)
        for (i in 1..20) {
            ring.push(ByteArray(200) { 0x65 }, ptsUs = 4_000_000L + i * 100_000L, isKeyFrame = true)
        }
        assertTrue(ring.currentBytes() <= 1024)
    }
}
