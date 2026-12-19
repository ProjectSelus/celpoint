package com.celpoint.feature.camera

import kotlin.math.abs

/**
 * Detector de movimento leve na grade 64x48 sobre o plano Y (luminância pura).
 * Combina o fundo exponencial com cancelamento de brilho global (MIT, EyeSpy) e a
 * máscara de zonas ignoradas por célula (MIT, Simple-Motion-Cam).
 */
class AdaptiveMotionDetector(
    val gridWidth: Int = 64,
    val gridHeight: Int = 48
) {
    private var background: FloatArray? = null
    private var warmupCount = 0
    private var hitStreak = 0

    @Volatile
    var sensitivity: Int = 5

    @Volatile
    private var mask = MotionMask.DetectorMask(
        MotionMask.COARSE_COLS,
        MotionMask.COARSE_ROWS,
        emptySet()
    )

    @Volatile
    private var resetPending = false

    private val areaThresholds = floatArrayOf(
        0.12f, 0.08f, 0.05f, 0.035f, 0.025f,
        0.018f, 0.012f, 0.008f, 0.005f, 0.003f
    )

    fun setMask(detectorMask: MotionMask.DetectorMask) {
        mask = detectorMask
    }

    fun requestReset() {
        resetPending = true
    }

    data class AnalysisResult(
        val triggered: Boolean,
        val changedFraction: Float,
        val warmingUp: Boolean,
        val globalLightReset: Boolean
    )

    /**
     * Analisa uma grade de luminância [luma] com exatamente [gridWidth] * [gridHeight] floats (0f..255f)
     * ou bytes convertidos pelo caller.
     */
    @Synchronized
    fun analyzeGrid(luma: FloatArray): AnalysisResult {
        require(luma.size == gridWidth * gridHeight) {
            "Grade esperada: ${gridWidth}x${gridHeight}, recebida: ${luma.size}"
        }
        if (resetPending) {
            resetPending = false
            background = null
            warmupCount = 0
            hitStreak = 0
        }

        val model = background
        if (model == null || warmupCount < WARMUP_FRAMES) {
            background = luma.copyOf()
            warmupCount++
            return AnalysisResult(
                triggered = false,
                changedFraction = -1f,
                warmingUp = true,
                globalLightReset = false
            )
        }

        val currentMask = mask
        val ignored = currentMask.cells
        val mCols = currentMask.cols
        val mRows = currentMask.rows

        var sumDiff = 0f
        var counted = 0
        for (gy in 0 until gridHeight) {
            val mr = (gy * mRows) / gridHeight
            for (gx in 0 until gridWidth) {
                val idx = gy * gridWidth + gx
                if (ignored.isNotEmpty()) {
                    val mc = (gx * mCols) / gridWidth
                    if ((mr * mCols + mc) in ignored) continue
                }
                sumDiff += luma[idx] - model[idx]
                counted++
            }
        }

        if (counted == 0) {
            return AnalysisResult(
                triggered = false,
                changedFraction = 0f,
                warmingUp = false,
                globalLightReset = false
            )
        }

        val meanDiff = sumDiff / counted
        var changed = 0

        for (gy in 0 until gridHeight) {
            val mr = (gy * mRows) / gridHeight
            for (gx in 0 until gridWidth) {
                val idx = gy * gridWidth + gx
                if (ignored.isNotEmpty()) {
                    val mc = (gx * mCols) / gridWidth
                    if ((mr * mCols + mc) in ignored) {
                        model[idx] = model[idx] * 0.93f + luma[idx] * 0.07f
                        continue
                    }
                }
                if (abs(luma[idx] - model[idx] - meanDiff) > PIXEL_DELTA) {
                    changed++
                }
                model[idx] = model[idx] * 0.93f + luma[idx] * 0.07f
            }
        }

        val frac = changed.toFloat() / counted
        if (frac > GLOBAL_LIGHT_RESET_FRACTION) {
            background = luma.copyOf()
            hitStreak = 0
            return AnalysisResult(
                triggered = false,
                changedFraction = 0f,
                warmingUp = false,
                globalLightReset = true
            )
        }

        val sensIdx = (sensitivity - 1).coerceIn(0, areaThresholds.lastIndex)
        val threshold = areaThresholds[sensIdx]
        hitStreak = if (frac >= threshold) hitStreak + 1 else 0
        return AnalysisResult(
            triggered = hitStreak >= REQUIRED_HITS,
            changedFraction = frac,
            warmingUp = false,
            globalLightReset = false
        )
    }

    fun analyzeLumaBytes(gray: ByteArray, srcWidth: Int, srcHeight: Int): AnalysisResult {
        require(srcWidth > 0 && srcHeight > 0 && gray.size >= srcWidth * srcHeight) {
            "Buffer Y invalido para $srcWidth x $srcHeight"
        }
        val grid = FloatArray(gridWidth * gridHeight)
        for (gy in 0 until gridHeight) {
            val sy = (gy * srcHeight) / gridHeight
            val rowOffset = sy * srcWidth
            for (gx in 0 until gridWidth) {
                val sx = (gx * srcWidth) / gridWidth
                grid[gy * gridWidth + gx] = (gray[rowOffset + sx].toInt() and 0xFF).toFloat()
            }
        }
        return analyzeGrid(grid)
    }

    companion object {
        private const val WARMUP_FRAMES = 8
        private const val PIXEL_DELTA = 22f
        private const val GLOBAL_LIGHT_RESET_FRACTION = 0.65f
        private const val REQUIRED_HITS = 2
    }
}
