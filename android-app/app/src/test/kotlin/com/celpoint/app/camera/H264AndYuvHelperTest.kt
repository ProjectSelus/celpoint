package com.celpoint.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class H264AndYuvHelperTest {
    @Test
    fun splitAnnexBHandles3And4ByteStartCodes() {
        val stream = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, // SPS (4-byte start code)
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C       // PPS (3-byte start code)
        )
        val nals = LiveH264Encoder.splitAnnexB(stream)
        assertEquals(2, nals.size)
        assertEquals(7, nals[0][0].toInt() and 0x1F)
        assertEquals(8, nals[1][0].toInt() and 0x1F)
    }

    @Test
    fun writeSolidYuv420HandlesNon16Aligned540pStrideAndSliceHeight() {
        val (nv12, lenSemi) = YuvFrameHelper.writeSolidYuv420ForTest(
            yVal = 0x50,
            uVal = 0x30,
            vVal = 0x70,
            dstW = 960,
            dstH = 540,
            stride = 1024,
            sliceHeight = 544,
            semiPlanar = true
        )
        assertEquals(1024 * 544 * 3 / 2, lenSemi)
        assertEquals(0x50.toByte(), nv12[0])
        assertEquals(0x50.toByte(), nv12[539 * 1024 + 959])
        val uvStart = 1024 * 544
        assertEquals(0x30.toByte(), nv12[uvStart])
        assertEquals(0x70.toByte(), nv12[uvStart + 1])

        val (i420, lenPlanar) = YuvFrameHelper.writeSolidYuv420ForTest(
            yVal = 0x20,
            uVal = 0x44,
            vVal = 0x66,
            dstW = 960,
            dstH = 540,
            stride = 1024,
            sliceHeight = 544,
            semiPlanar = false
        )
        assertTrue(lenPlanar == nv12.size)
        assertEquals(0x44.toByte(), i420[uvStart])
        val vStart = uvStart + 512 * (544 / 2)
        assertEquals(0x66.toByte(), i420[vStart])
    }
}
