package com.celpoint.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tensorflow.lite.DataType

class TfliteObjectDetectorTest {

    @Test
    fun coco90LabelMapHasExactTenGapsAndBoundaryClasses() {
        val labels = TfliteObjectDetector.DEFAULT_COCO_LABELS
        assertEquals(90, labels.size)

        val expectedGaps = listOf(11, 25, 28, 29, 44, 65, 67, 68, 70, 82)
        for (gap in expectedGaps) {
            assertEquals("Gap index $gap should be ???", "???", labels[gap])
            assertNull("Gap index $gap should resolve to null", TfliteObjectDetector.resolveLabel(gap))
        }

        assertEquals("person", TfliteObjectDetector.resolveLabel(0))
        assertEquals("bird", TfliteObjectDetector.resolveLabel(15))
        assertEquals("cat", TfliteObjectDetector.resolveLabel(16))
        assertEquals("dog", TfliteObjectDetector.resolveLabel(17))
        assertEquals("toothbrush", TfliteObjectDetector.resolveLabel(89))
        assertNull(TfliteObjectDetector.resolveLabel(-1))
        assertNull(TfliteObjectDetector.resolveLabel(90))
    }

    @Test
    fun parseLabelLinesStripsUtf8BomAndPreservesInternalBlankLines() {
        val bomBackground = TfliteObjectDetector.parseLabelLines(
            listOf("\uFEFF???", "  person ", "", "car", "   ")
        )
        assertTrue(bomBackground.strippedLeadingBackground)
        assertEquals(listOf("person", "", "car"), bomBackground.labels)
        assertEquals("person", TfliteObjectDetector.resolveLabel(0, bomBackground.labels))
        assertNull(TfliteObjectDetector.resolveLabel(1, bomBackground.labels))
        assertEquals("car", TfliteObjectDetector.resolveLabel(2, bomBackground.labels))

        val bomDirect = TfliteObjectDetector.parseLabelLines(
            listOf("\uFEFFperson", "dog", " ")
        )
        assertFalse(bomDirect.strippedLeadingBackground)
        assertEquals(listOf("person", "dog"), bomDirect.labels)
        assertEquals("person", TfliteObjectDetector.resolveLabel(0, bomDirect.labels))
    }

    @Test
    fun resolveOutputLayoutPreservesMaxDetectionsAbove100AndIgnoresConcatOrScatter() {
        // TF1 standard layout with maxDetections = 10, 150, 300
        for (maxDet in listOf(10, 150, 300)) {
            val tf1Specs = listOf(
                TfliteObjectDetector.Companion.TensorSpec(0, "TFLite_Detection_PostProcess", intArrayOf(1, maxDet, 4), DataType.FLOAT32),
                TfliteObjectDetector.Companion.TensorSpec(1, "TFLite_Detection_PostProcess:1", intArrayOf(1, maxDet), DataType.FLOAT32),
                TfliteObjectDetector.Companion.TensorSpec(2, "TFLite_Detection_PostProcess:2", intArrayOf(1, maxDet), DataType.FLOAT32),
                TfliteObjectDetector.Companion.TensorSpec(3, "TFLite_Detection_PostProcess:3", intArrayOf(1), DataType.FLOAT32)
            )
            val layout = TfliteObjectDetector.resolveOutputLayout(tf1Specs)
            assertNotNull(layout)
            assertEquals(maxDet, layout!!.maxDetections)
            assertEquals(0, layout.boxesIndex)
            assertEquals(1 to 2, layout.ambiguousVectorPair)
            assertEquals(3, layout.countIndex)
        }

        // TF2 reordered layout with named tensors
        val tf2Named = listOf(
            TfliteObjectDetector.Companion.TensorSpec(0, "detection_scores", intArrayOf(1, 25), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(1, "detection_boxes", intArrayOf(1, 25, 4), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(2, "num_detections", intArrayOf(1), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(3, "detection_classes", intArrayOf(1, 25), DataType.FLOAT32)
        )
        val layoutNamed = TfliteObjectDetector.resolveOutputLayout(tf2Named)
        assertNotNull(layoutNamed)
        assertEquals(1, layoutNamed!!.boxesIndex)
        assertEquals(3, layoutNamed.classesIndex)
        assertEquals(0, layoutNamed.scoresIndex)
        assertNull(layoutNamed.ambiguousVectorPair)
        assertEquals(2, layoutNamed.countIndex)

        // Substring trap: "concat_1" and "scatter_nd" must NOT match "cat" as classes
        val concatTrap = listOf(
            TfliteObjectDetector.Companion.TensorSpec(0, "boxes", intArrayOf(1, 20, 4), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(1, "concat_1", intArrayOf(1, 20), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(2, "scatter_nd", intArrayOf(1, 20), DataType.FLOAT32)
        )
        val trapLayout = TfliteObjectDetector.resolveOutputLayout(concatTrap)
        assertNotNull(trapLayout)
        assertNull(trapLayout!!.classesIndex)
        assertNull(trapLayout.scoresIndex)
        assertEquals(1 to 2, trapLayout.ambiguousVectorPair)

        // Invalid shapes rejected
        val invalidZeroMax = listOf(
            TfliteObjectDetector.Companion.TensorSpec(0, "boxes", intArrayOf(1, 0, 4), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(1, "classes", intArrayOf(1, 0), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(2, "scores", intArrayOf(1, 0), DataType.FLOAT32)
        )
        assertNull(TfliteObjectDetector.resolveOutputLayout(invalidZeroMax))

        val invalidBoxDim = listOf(
            TfliteObjectDetector.Companion.TensorSpec(0, "boxes", intArrayOf(1, 10, 3), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(1, "classes", intArrayOf(1, 10), DataType.FLOAT32),
            TfliteObjectDetector.Companion.TensorSpec(2, "scores", intArrayOf(1, 10), DataType.FLOAT32)
        )
        assertNull(TfliteObjectDetector.resolveOutputLayout(invalidBoxDim))
    }

    @Test
    fun selectClassesAndScoresHandlesSwappedOrderNaNAndBinaryTie() {
        val classesData = floatArrayOf(0f, 16f, 2f, 0f)
        val scoresData = floatArrayOf(0.92f, 0.71f, 0.55f, 0.1f)

        val (c1, s1) = TfliteObjectDetector.selectClassesAndScores(classesData, scoresData, validCount = 4)
        assertSame(classesData, c1)
        assertSame(scoresData, s1)

        val (c2, s2) = TfliteObjectDetector.selectClassesAndScores(scoresData, classesData, validCount = 4)
        assertSame(classesData, c2)
        assertSame(scoresData, s2)

        // NaN / Infinity safety (must not throw NaN.roundToInt() and must return null = ambiguous)
        val nanVec = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, 0.5f)
        val finiteScores = floatArrayOf(0.8f, 0.2f, 0.1f)
        assertNull(TfliteObjectDetector.disambiguateVectorOrder(nanVec, finiteScores, validCount = 3))

        // Empty scene trap: classes=[1, 0, 0] vs scores=[0, 0, 0] must NOT invert and invent "person" at 1.0
        val emptyClasses = floatArrayOf(1f, 0f, 0f)
        val zeroScores = floatArrayOf(0f, 0f, 0f)
        assertNull(TfliteObjectDetector.disambiguateVectorOrder(emptyClasses, zeroScores, validCount = 3))
        val (ec, es) = TfliteObjectDetector.selectClassesAndScores(
            first = emptyClasses,
            second = zeroScores,
            validCount = 3,
            preferredFirstIsClasses = true
        )
        assertSame(emptyClasses, ec)
        assertSame(zeroScores, es)

        // {0, 1} tie-breaker when BOTH vectors contain 1.0f: increasing classes [0, 1, 0] vs non-increasing scores [1, 1, 0]
        val binaryClasses = floatArrayOf(0f, 1f, 0f)
        val binaryScores = floatArrayOf(1f, 1f, 0f)
        assertEquals(false, TfliteObjectDetector.disambiguateVectorOrder(binaryScores, binaryClasses, validCount = 3))
        val (tc1, ts1) = TfliteObjectDetector.selectClassesAndScores(
            first = binaryScores,
            second = binaryClasses,
            validCount = 3,
            preferredFirstIsClasses = true
        )
        assertSame(binaryClasses, tc1)
        assertSame(binaryScores, ts1)
    }

    @Test
    fun quantizeInt8ChannelHandlesCommonDomainsAndInvalidFallback() {
        // [0, 1] domain
        assertEquals((-128).toByte(), TfliteObjectDetector.quantizeInt8Channel(0, 1.0f / 255.0f, -128))
        assertEquals(127.toByte(), TfliteObjectDetector.quantizeInt8Channel(255, 1.0f / 255.0f, -128))

        // [-1, 1] domain (1/128f: channel=0 -> -128, channel=128 -> +0.502 -> 1, channel=255 -> 127)
        assertEquals((-128).toByte(), TfliteObjectDetector.quantizeInt8Channel(0, 1.0f / 128.0f, 0))
        assertEquals(1.toByte(), TfliteObjectDetector.quantizeInt8Channel(128, 1.0f / 128.0f, 0))
        assertEquals(127.toByte(), TfliteObjectDetector.quantizeInt8Channel(255, 1.0f / 128.0f, 0))

        // [-1, 1] domain (1/127.5f rounds slightly up in Float32: -1.0 / scale ~= -127.49999 -> -127)
        assertEquals((-127).toByte(), TfliteObjectDetector.quantizeInt8Channel(0, 1.0f / 127.5f, 0))
        assertEquals(0.toByte(), TfliteObjectDetector.quantizeInt8Channel(128, 1.0f / 127.5f, 0))
        assertEquals(127.toByte(), TfliteObjectDetector.quantizeInt8Channel(255, 1.0f / 127.5f, 0))

        // [0, 255] domain
        assertEquals((-128).toByte(), TfliteObjectDetector.quantizeInt8Channel(0, 1.0f, -128))
        assertEquals(127.toByte(), TfliteObjectDetector.quantizeInt8Channel(255, 1.0f, -128))

        // Invalid quantization params (scale <= 0 or zeroPoint = 128) still produce valid INT8 [-128..127]
        assertEquals((-128).toByte(), TfliteObjectDetector.quantizeInt8Channel(0, 0f, 128))
        assertEquals(127.toByte(), TfliteObjectDetector.quantizeInt8Channel(255, -1f, 128))
        assertEquals(0.toByte(), TfliteObjectDetector.quantizeInt8Channel(128, 1.0f / 127.5f, 128))
    }
}
