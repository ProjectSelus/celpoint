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

    @Test
    fun chooseBestAvcCodecPrioritizesHardwareAndFlexibleYuv() {
        val swFlex = LiveH264Encoder.CodecCandidate(
            name = "c2.android.avc.encoder",
            isHardwareAccelerated = false,
            isSoftwareOnly = true,
            colorFormats = setOf(
                LiveH264Encoder.COLOR_FMT_YUV420_FLEXIBLE,
                LiveH264Encoder.COLOR_FMT_YUV420_SEMI_PLANAR
            )
        )
        val hwPlanar = LiveH264Encoder.CodecCandidate(
            name = "OMX.hw.planar",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_PLANAR)
        )
        val hwFlex = LiveH264Encoder.CodecCandidate(
            name = "c2.hw.flex",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_FLEXIBLE)
        )
        val hwSemi = LiveH264Encoder.CodecCandidate(
            name = "c2.hw.semi",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_SEMI_PLANAR)
        )

        val picked1 = LiveH264Encoder.chooseBestAvcCodec(listOf(swFlex, hwPlanar, hwSemi, hwFlex))
        assertEquals("c2.hw.flex", picked1.name)
        assertTrue(picked1.hardwareAccelerated)
        assertTrue(picked1.flexibleYuv)

        val picked2 = LiveH264Encoder.chooseBestAvcCodec(listOf(swFlex, hwPlanar, hwSemi))
        assertEquals("c2.hw.semi", picked2.name)
        assertTrue(picked2.hardwareAccelerated)
        assertEquals(false, picked2.flexibleYuv)

        val picked3 = LiveH264Encoder.chooseBestAvcCodec(listOf(swFlex, hwPlanar))
        assertEquals("OMX.hw.planar", picked3.name)
        assertTrue(picked3.hardwareAccelerated)
        assertEquals(false, picked3.semiPlanar)

        val picked4 = LiveH264Encoder.chooseBestAvcCodec(listOf(swFlex))
        assertEquals("c2.android.avc.encoder", picked4.name)
        assertEquals(false, picked4.hardwareAccelerated)
        assertTrue(picked4.flexibleYuv)
    }

    @Test
    fun buildAccessUnitAnnexBCombinesVclSlicesAndSkipsStandaloneNonVcl() {
        val sei = byteArrayOf(0x06, 0x05, 0x01)
        val aud = byteArrayOf(0x09, 0xF0.toByte())
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val idr1 = byteArrayOf(0x65, 0x11)
        val idr2 = byteArrayOf(0x65, 0x22)

        assertEquals(null, LiveH264Encoder.buildAccessUnitAnnexB(listOf(sei, aud, sps)))

        val built = LiveH264Encoder.buildAccessUnitAnnexB(listOf(aud, sps, sei, idr1, idr2))!!
        assertTrue(built.second)
        val parts = LiveH264Encoder.splitAnnexB(built.first)
        assertEquals(3, parts.size)
        assertEquals(6, parts[0][0].toInt() and 0x1F)
        assertEquals(5, parts[1][0].toInt() and 0x1F)
        assertEquals(0x11.toByte(), parts[1][1])
        assertEquals(5, parts[2][0].toInt() and 0x1F)
        assertEquals(0x22.toByte(), parts[2][1])
    }

    @Test
    fun fillRotatedNv21PlanesHandlesRectangular8x4AllRotations() {
        val srcW = 8
        val srcH = 4
        val yRs = 10
        val yBytes = ByteArray(yRs * srcH)
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                yBytes[y * yRs + x] = (y * 10 + x).toByte()
            }
        }
        val cW = srcW / 2
        val cH = srcH / 2
        val uBytes = ByteArray(cW * cH) { idx -> (100 + idx).toByte() }
        val vBytes = ByteArray(cW * cH) { idx -> (200 + idx).toByte() }
        val out = ByteArray(srcW * srcH * 3 / 2)

        // 0° CW: 8x4, NV21 V antes de U
        val d0 = YuvFrameHelper.fillRotatedNv21Planes(
            srcW, srcH, ByteBuffer.wrap(yBytes), yRs, 1,
            ByteBuffer.wrap(uBytes), cW, 1,
            ByteBuffer.wrap(vBytes), cW, 1,
            0, out
        )
        assertEquals(8 to 4, d0)
        assertEquals(0.toByte(), out[0])
        assertEquals(37.toByte(), out[3 * 8 + 7])
        assertEquals(200.toByte(), out[32])
        assertEquals(100.toByte(), out[33])

        // 90° CW: 4x8
        val d90 = YuvFrameHelper.fillRotatedNv21Planes(
            srcW, srcH, ByteBuffer.wrap(yBytes), yRs, 1,
            ByteBuffer.wrap(uBytes), cW, 1,
            ByteBuffer.wrap(vBytes), cW, 1,
            90, out
        )
        assertEquals(4 to 8, d90)
        assertEquals(30.toByte(), out[0])      // (x=0, y=3) -> top-left
        assertEquals(0.toByte(), out[3])       // (x=0, y=0) -> top-right
        assertEquals(37.toByte(), out[7 * 4])  // (x=7, y=3) -> bottom-left
        assertEquals(204.toByte(), out[32])    // V at (cx=0, cy=1)
        assertEquals(104.toByte(), out[33])    // U at (cx=0, cy=1)

        // 180° CW: 8x4
        val d180 = YuvFrameHelper.fillRotatedNv21Planes(
            srcW, srcH, ByteBuffer.wrap(yBytes), yRs, 1,
            ByteBuffer.wrap(uBytes), cW, 1,
            ByteBuffer.wrap(vBytes), cW, 1,
            180, out
        )
        assertEquals(8 to 4, d180)
        assertEquals(37.toByte(), out[0])
        assertEquals(0.toByte(), out[31])
        assertEquals(207.toByte(), out[32])
        assertEquals(107.toByte(), out[33])

        // 270° CW: 4x8
        val d270 = YuvFrameHelper.fillRotatedNv21Planes(
            srcW, srcH, ByteBuffer.wrap(yBytes), yRs, 1,
            ByteBuffer.wrap(uBytes), cW, 1,
            ByteBuffer.wrap(vBytes), cW, 1,
            270, out
        )
        assertEquals(4 to 8, d270)
        assertEquals(7.toByte(), out[0])       // (x=7, y=0) -> top-left
        assertEquals(37.toByte(), out[3])      // (x=7, y=3) -> top-right
        assertEquals(0.toByte(), out[7 * 4])   // (x=0, y=0) -> bottom-left
        assertEquals(203.toByte(), out[32])    // V at (cx=3, cy=0)
        assertEquals(103.toByte(), out[33])    // U at (cx=3, cy=0)
    }

    @Test
    fun rankAvcCodecsFiltersUnsupportedSizeAndBuildsFallbackOrder() {
        val hwUnsupported = LiveH264Encoder.CodecCandidate(
            name = "c2.hw.no960x544",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_FLEXIBLE),
            supportedSize = false
        )
        val hwOk = LiveH264Encoder.CodecCandidate(
            name = "c2.hw.ok",
            isHardwareAccelerated = true,
            isSoftwareOnly = false,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_SEMI_PLANAR),
            supportedSize = true
        )
        val swOk = LiveH264Encoder.CodecCandidate(
            name = "c2.android.avc.encoder",
            isHardwareAccelerated = false,
            isSoftwareOnly = true,
            colorFormats = setOf(LiveH264Encoder.COLOR_FMT_YUV420_FLEXIBLE),
            supportedSize = true
        )
        val ranked = LiveH264Encoder.rankAvcCodecs(listOf(swOk, hwUnsupported, hwOk))
        assertEquals(listOf("c2.hw.ok", "c2.android.avc.encoder"), ranked.map { it.name })
    }

    @Test
    fun splitAnnexBHandlesEmptyInputAndMultipleLeadingZeroBytes() {
        assertTrue(LiveH264Encoder.splitAnnexB(ByteArray(0)).isEmpty())
        val stream = byteArrayOf(
            0x00, 0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x1F,
            0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte()
        )
        val parts = LiveH264Encoder.splitAnnexB(stream)
        assertEquals(2, parts.size)
        assertEquals(3, parts[0].size) // sem trailing 0x00 extra
        assertEquals(0x67.toByte(), parts[0][0])
        assertEquals(2, parts[1].size)
        assertEquals(0x68.toByte(), parts[1][0])
    }

    @Test
    fun buildAccessUnitAnnexBHandlesPFrameAndStripsPps() {
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)
        val pSlice = byteArrayOf(0x41, 0x9A.toByte())
        val built = LiveH264Encoder.buildAccessUnitAnnexB(listOf(pps, pSlice))!!
        assertEquals(false, built.second)
        val parts = LiveH264Encoder.splitAnnexB(built.first)
        assertEquals(1, parts.size)
        assertEquals(1, parts[0][0].toInt() and 0x1F)
    }

    @Test
    fun fillYuv420PlanesWithStrideDownscales720pTo960x544() {
        val srcW = 1280
        val srcH = 720
        val dstW = 960
        val dstH = 544
        val yRs = 1312
        val yBytes = ByteArray(yRs * srcH) { idx ->
            val x = idx % yRs
            val y = idx / yRs
            if (x < srcW) ((x + y) and 0xFF).toByte() else 0
        }
        val uBytes = ByteArray((srcW / 2) * (srcH / 2)) { 0x33 }
        val vBytes = ByteArray((srcW / 2) * (srcH / 2)) { 0x77 }
        val out = ByteArray(dstW * dstH * 3 / 2)
        val len = YuvFrameHelper.fillYuv420PlanesWithStride(
            srcW, srcH,
            ByteBuffer.wrap(yBytes), yRs, 1,
            ByteBuffer.wrap(uBytes), srcW / 2, 1,
            ByteBuffer.wrap(vBytes), srcW / 2, 1,
            dstW, dstH,
            dstW, dstH,
            semiPlanar = true,
            out = out
        )
        assertEquals(dstW * dstH * 3 / 2, len)
        assertEquals(0.toByte(), out[0])
        assertEquals(0x33.toByte(), out[dstW * dstH])
        assertEquals(0x77.toByte(), out[dstW * dstH + 1])
    }

    @Test
    fun fillRotatedNv21PlanesHandlesInterleavedChromaWithPaddedStride() {
        val srcW = 8
        val srcH = 4
        val yRs = 10
        val yBytes = ByteArray(yRs * srcH) { idx ->
            val x = idx % yRs
            val y = idx / yRs
            if (x < srcW) (y * 10 + x).toByte() else 0
        }
        val cW = srcW / 2
        val cH = srcH / 2
        val uvRs = 10 // > 2 * cW
        val interleaved = ByteArray(uvRs * cH)
        for (cy in 0 until cH) {
            for (cx in 0 until cW) {
                interleaved[cy * uvRs + cx * 2] = (100 + cy * 10 + cx).toByte()     // U
                interleaved[cy * uvRs + cx * 2 + 1] = (200 + cy * 10 + cx).toByte() // V
            }
        }
        val uBuf = ByteBuffer.wrap(interleaved)
        val vBuf = ByteBuffer.wrap(interleaved, 1, interleaved.size - 1).slice()
        val out = ByteArray(srcW * srcH * 3 / 2)

        // 90° CW: 4x8 -> cW=2, cH=4
        val dims90 = YuvFrameHelper.fillRotatedNv21Planes(
            srcW, srcH, ByteBuffer.wrap(yBytes), yRs, 1,
            uBuf, uvRs, 2,
            vBuf, uvRs, 2,
            90, out
        )
        assertEquals(4 to 8, dims90)
        // (cx=0, cy=0) -> src (0, 1); (cx=1, cy=0) -> src (0, 0); (cx=0, cy=3) -> src (3, 1)
        assertEquals(210.toByte(), out[32])
        assertEquals(110.toByte(), out[33])
        assertEquals(200.toByte(), out[34])
        assertEquals(100.toByte(), out[35])
        assertEquals(213.toByte(), out[32 + 3 * 4])
        assertEquals(113.toByte(), out[33 + 3 * 4])
    }
}
