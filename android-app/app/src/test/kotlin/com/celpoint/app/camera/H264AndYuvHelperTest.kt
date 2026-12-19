package com.celpoint.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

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

    @Test
    fun fillYuv420PlanesWithStrideHandlesInterleavedChromaAndNonAlignedDimensions() {
        val srcW = 960
        val srcH = 540
        val dstW = 960
        val dstH = 540
        val encStride = 1024
        val encSlice = 544

        // Realistic CameraX planes: padded yRowStride > srcW, interleaved UV with pixelStride = 2
        val yRs = 992
        val yBytes = ByteArray(yRs * srcH)
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                yBytes[y * yRs + x] = ((x + y * 3) and 0xFF).toByte()
            }
        }
        val cW = srcW / 2
        val cH = srcH / 2
        val uvRs = 976 // padded row stride > 2 * cW
        val interleaved = ByteArray(uvRs * cH)
        for (cy in 0 until cH) {
            for (cx in 0 until cW) {
                interleaved[cy * uvRs + cx * 2] = ((cx * 5 + cy) and 0xFF).toByte()        // U
                interleaved[cy * uvRs + cx * 2 + 1] = ((cx + cy * 7 + 17) and 0xFF).toByte() // V
            }
        }
        val uBuf = ByteBuffer.wrap(interleaved)
        val vBuf = ByteBuffer.wrap(interleaved, 1, interleaved.size - 1).slice()
        val yBuf = ByteBuffer.wrap(yBytes)

        val outSemi = ByteArray(encStride * encSlice * 3 / 2)
        val semiLen = YuvFrameHelper.fillYuv420PlanesWithStride(
            srcW = srcW, srcH = srcH,
            yBuf = yBuf, yRs = yRs, yPs = 1,
            uBuf = uBuf, uRs = uvRs, uPs = 2,
            vBuf = vBuf, vRs = uvRs, vPs = 2,
            dstW = dstW, dstH = dstH,
            stride = encStride, sliceHeight = encSlice,
            semiPlanar = true,
            out = outSemi
        )
        assertEquals(encStride * encSlice * 3 / 2, semiLen)
        // Check Y corners & interior spatial coordinate
        assertEquals(((0 + 0 * 3) and 0xFF).toByte(), outSemi[0])
        assertEquals(((123 + 211 * 3) and 0xFF).toByte(), outSemi[211 * encStride + 123])
        assertEquals(((959 + 539 * 3) and 0xFF).toByte(), outSemi[539 * encStride + 959])
        // Check NV12 interleaved chroma
        val uvStart = encStride * encSlice
        val testCx = 200
        val testCy = 100
        assertEquals(((testCx * 5 + testCy) and 0xFF).toByte(), outSemi[uvStart + testCy * encStride + testCx * 2])
        assertEquals(((testCx + testCy * 7 + 17) and 0xFF).toByte(), outSemi[uvStart + testCy * encStride + testCx * 2 + 1])

        // Check I420 planar chroma with same interleaved CameraX source
        val outPlanar = ByteArray(encStride * encSlice * 3 / 2)
        val planarLen = YuvFrameHelper.fillYuv420PlanesWithStride(
            srcW = srcW, srcH = srcH,
            yBuf = yBuf, yRs = yRs, yPs = 1,
            uBuf = uBuf, uRs = uvRs, uPs = 2,
            vBuf = vBuf, vRs = uvRs, vPs = 2,
            dstW = dstW, dstH = dstH,
            stride = encStride, sliceHeight = encSlice,
            semiPlanar = false,
            out = outPlanar
        )
        assertEquals(encStride * encSlice * 3 / 2, planarLen)
        val uStride = encStride / 2
        val vStart = uvStart + uStride * (encSlice / 2)
        assertEquals(((testCx * 5 + testCy) and 0xFF).toByte(), outPlanar[uvStart + testCy * uStride + testCx])
        assertEquals(((testCx + testCy * 7 + 17) and 0xFF).toByte(), outPlanar[vStart + testCy * uStride + testCx])
    }

    @Test
    fun mapRotatedSourceCoordHandlesNonSquareRectangularDimensions() {
        val srcW = 160
        val srcH = 80

        // Portrait destination (dstW != dstH) catches any accidental dstW/dstH swap
        val dstW = 40
        val dstH = 80

        // 0° CW
        assertEquals(0 to 0, YuvFrameHelper.mapRotatedSourceCoord(0, 0, dstW, dstH, srcW, srcH, 0))
        assertEquals(156 to 79, YuvFrameHelper.mapRotatedSourceCoord(39, 79, dstW, dstH, srcW, srcH, 0))
        assertEquals(40 to 60, YuvFrameHelper.mapRotatedSourceCoord(10, 60, dstW, dstH, srcW, srcH, 0))

        // 90° CW: sx = dstY * srcW / dstH, sy = srcH - 1 - (dstX * srcH / dstW)
        assertEquals(0 to 79, YuvFrameHelper.mapRotatedSourceCoord(0, 0, dstW, dstH, srcW, srcH, 90))
        assertEquals(0 to 1, YuvFrameHelper.mapRotatedSourceCoord(39, 0, dstW, dstH, srcW, srcH, 90))
        assertEquals(158 to 79, YuvFrameHelper.mapRotatedSourceCoord(0, 79, dstW, dstH, srcW, srcH, 90))
        assertEquals(120 to 59, YuvFrameHelper.mapRotatedSourceCoord(10, 60, dstW, dstH, srcW, srcH, 90))

        // 180° CW: sx = srcW - 1 - (dstX * srcW / dstW), sy = srcH - 1 - (dstY * srcH / dstH)
        assertEquals(159 to 79, YuvFrameHelper.mapRotatedSourceCoord(0, 0, dstW, dstH, srcW, srcH, 180))
        assertEquals(3 to 0, YuvFrameHelper.mapRotatedSourceCoord(39, 79, dstW, dstH, srcW, srcH, 180))
        assertEquals(119 to 19, YuvFrameHelper.mapRotatedSourceCoord(10, 60, dstW, dstH, srcW, srcH, 180))

        // 270° CW: sx = srcW - 1 - (dstY * srcW / dstH), sy = dstX * srcH / dstW
        assertEquals(159 to 0, YuvFrameHelper.mapRotatedSourceCoord(0, 0, dstW, dstH, srcW, srcH, 270))
        assertEquals(159 to 78, YuvFrameHelper.mapRotatedSourceCoord(39, 0, dstW, dstH, srcW, srcH, 270))
        assertEquals(1 to 0, YuvFrameHelper.mapRotatedSourceCoord(0, 79, dstW, dstH, srcW, srcH, 270))
        assertEquals(39 to 20, YuvFrameHelper.mapRotatedSourceCoord(10, 60, dstW, dstH, srcW, srcH, 270))

        // Landscape destination (dstW = 80, dstH = 40)
        assertEquals(40 to 69, YuvFrameHelper.mapRotatedSourceCoord(10, 10, 80, 40, srcW, srcH, 90))
        assertEquals(119 to 10, YuvFrameHelper.mapRotatedSourceCoord(10, 10, 80, 40, srcW, srcH, 270))
    }
}
