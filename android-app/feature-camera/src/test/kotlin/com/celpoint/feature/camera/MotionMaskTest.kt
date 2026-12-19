package com.celpoint.feature.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionMaskTest {
    @Test
    fun roundTripEncodeParseAndResampleWork() {
        val m = MotionMask.empty(16, 12)
            .withCell(0, 0, true)
            .withCell(15, 11, true)
            .withCell(4, 3, true)

        val encoded = MotionMask.encode(m)
        assertTrue(encoded.startsWith("g16x12:"))

        val decoded = MotionMask.parseStrict(encoded)
        assertEquals(3, decoded.count())
        assertTrue(decoded[0, 0])
        assertTrue(decoded[15, 11])
        assertTrue(decoded[4, 3])
        assertFalse(decoded[1, 0])

        val fine = MotionMask.resample(decoded, 32, 24)
        assertEquals(32, fine.cols)
        assertEquals(24, fine.rows)
        assertTrue(fine[0, 0])
        assertTrue(fine[31, 23])
    }

    @Test
    fun rotationTransformsDisplayMaskToSensorOrientation() {
        val m = MotionMask.empty(16, 12).withCell(0, 0, true)
        val rot90 = MotionMask.toDetectorCells(m, 90)
        assertEquals(12, rot90.cols)
        assertEquals(16, rot90.rows)
        // Em 90° CW: sc=0, sr=0 -> (c-1-dr)=0 => dr=15, dc=0 => index = 15 * 12 + 0
        assertTrue((15 * 12) in rot90.cells)

        val rot180 = MotionMask.toDetectorCells(m, 180)
        assertEquals(16, rot180.cols)
        assertEquals(12, rot180.rows)
        assertTrue((11 * 16 + 15) in rot180.cells)

        val rot270 = MotionMask.toDetectorCells(m, 270)
        assertEquals(12, rot270.cols)
        assertEquals(16, rot270.rows)
        assertTrue(11 in rot270.cells)

        assertThrows(IllegalArgumentException::class.java) {
            MotionMask.parseStrict("invalid-mask")
        }
    }
}
