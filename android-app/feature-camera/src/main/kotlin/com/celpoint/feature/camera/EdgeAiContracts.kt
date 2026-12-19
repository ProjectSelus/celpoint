package com.celpoint.feature.camera

/**
 * Contratos puros (JVM) para detecção local em Estágio 1 (sob demanda após Estágio 0 de movimento).
 */
data class AiDetection(
    val label: String,
    val rawLabel: String,
    val score: Float
)

interface EdgeAiClassifier {
    val backendName: String
    val modelLoaded: Boolean

    /**
     * Analisa imagem RGB/ARGB comprimida ou framebuffer em dimensões [width]x[height].
     * Retorna apenas detecções normalizadas para o pipeline do Celpoint.
     */
    fun classifyRgb(argbPixels: IntArray, width: Int, height: Int, minConfidence: Float): List<AiDetection>

    fun close() {}

    companion object {
        fun normalizeCocoLabel(raw: String): String? {
            val clean = raw.trim().lowercase()
            return when (clean) {
                "person", "man", "woman", "boy", "girl", "child" -> "person"
                "dog", "cat", "bird", "horse", "sheep", "cow", "pet", "animal" -> "pet"
                "car", "motorcycle", "motorbike", "bus", "truck", "bicycle", "bike", "vehicle" -> "vehicle"
                else -> null
            }
        }
    }
}

class NoOpEdgeAiClassifier : EdgeAiClassifier {
    override val backendName: String = "MotionGate (sem detect.tflite)"
    override val modelLoaded: Boolean = false

    override fun classifyRgb(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        minConfidence: Float
    ): List<AiDetection> = emptyList()
}
