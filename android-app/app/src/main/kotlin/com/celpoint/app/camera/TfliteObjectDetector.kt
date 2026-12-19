package com.celpoint.app.camera

import android.content.Context
import com.celpoint.feature.camera.AiDetection
import com.celpoint.feature.camera.EdgeAiClassifier
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.round

/**
 * Detector TFLite local sem Google Play Services.
 * - Inicialização preguiçosa/off-Main-Thread via `initializeIfNeeded()`
 * - Mapa COCO 90 classes com as 10 lacunas oficiais (`???`) e remoção de BOM `\uFEFF`
 * - Descoberta dinâmica de layout de saída (TF1/TF2) sem limite artificial de 100 detecções
 * - Quantização segura para `INT8` (sem zeroPoint inválido `128`), `UINT8` e `FLOAT32`
 * - Pré-alocação única de todos os buffers de saída para evitar GC por frame
 */
class TfliteObjectDetector(context: Context) : EdgeAiClassifier {

    private val appContext: Context = context.applicationContext ?: context

    private var interpreter: Interpreter? = null
    @Volatile
    private var inputWidth = 300
    @Volatile
    private var inputHeight = 300
    private var inputDataType: DataType = DataType.UINT8
    private var quantScale = 1.0f / 127.5f
    private var quantZeroPoint = 0
    private var hasValidQuantParams = false
    private var inputBuffer: ByteBuffer? = null
    private var labels: List<String> = DEFAULT_COCO_LABELS

    private var outputLayout: OutputLayout? = null
    private var outBoxes: Array<Array<FloatArray>>? = null
    private var outVecA: Array<FloatArray>? = null
    private var outVecB: Array<FloatArray>? = null
    private var outCountFloat: FloatArray? = null
    private var outCountInt: IntArray? = null
    private var reusableOutputs: MutableMap<Int, Any>? = null
    private var latchedFirstIsClasses: Boolean? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var closed = false

    @Volatile
    override var backendName: String = "MotionGate (aguardando init)"
        private set

    @Volatile
    override var modelLoaded: Boolean = false
        private set

    fun requiredWidth(): Int = inputWidth
    fun requiredHeight(): Int = inputHeight

    @Synchronized
    fun initializeIfNeeded() {
        if (initialized || closed) return
        initialized = true
        loadModel(appContext)
    }

    private fun loadModel(context: Context) {
        val modelDirs = listOfNotNull(
            File(context.filesDir, "models"),
            context.getExternalFilesDir("models")
        )
        val candidates = listOf("detect.tflite", "efficientdet_lite0.tflite", "ssd_mobilenet_v1.tflite")
        val modelFile = modelDirs.asSequence()
            .flatMap { dir -> candidates.asSequence().map { File(dir, it) } }
            .firstOrNull { it.exists() && it.isFile && it.length() > 1024L }
            ?: run {
                backendName = "MotionGate (sem detect.tflite)"
                return
            }

        val labelFile = listOf("labels.txt", "labelmap.txt")
            .map { File(modelFile.parentFile, it) }
            .firstOrNull { it.exists() && it.isFile }
        if (labelFile != null) {
            val parsed = runCatching {
                parseLabelLines(labelFile.readLines())
            }.getOrNull()
            if (parsed != null && parsed.labels.isNotEmpty()) {
                labels = parsed.labels
            }
        }

        runCatching {
            val options = Interpreter.Options().apply {
                setNumThreads(2)
            }
            val interp = Interpreter(modelFile, options)
            val inTensor = interp.getInputTensor(0)
            val shape = inTensor.shape() // esperado: [1, H, W, 3]
            val inType = inTensor.dataType()
            val supportedInType = inType in setOf(DataType.UINT8, DataType.INT8, DataType.FLOAT32)
            val specs = (0 until interp.outputTensorCount).map { idx ->
                val t = interp.getOutputTensor(idx)
                TensorSpec(
                    index = idx,
                    name = t.name().orEmpty(),
                    shape = t.shape(),
                    dataType = t.dataType()
                )
            }
            val layout = resolveOutputLayout(specs)

            if (shape.size == 4 &&
                shape[0] == 1 &&
                shape[1] in 64..1024 &&
                shape[2] in 64..1024 &&
                shape[3] == 3 &&
                supportedInType &&
                layout != null
            ) {
                inputHeight = shape[1]
                inputWidth = shape[2]
                inputDataType = inType
                val qp = inTensor.quantizationParams()
                when (inType) {
                    DataType.INT8 -> {
                        if (qp != null && qp.scale.isFinite() && qp.scale > 0f && qp.zeroPoint in -128..127) {
                            quantScale = qp.scale
                            quantZeroPoint = qp.zeroPoint
                            hasValidQuantParams = true
                        } else {
                            quantScale = 1.0f / 127.5f
                            quantZeroPoint = 0
                            hasValidQuantParams = false
                        }
                    }
                    DataType.UINT8 -> {
                        quantScale = 1.0f
                        quantZeroPoint = 0
                        hasValidQuantParams = (qp != null && qp.scale.isFinite() && qp.scale > 0f)
                    }
                    else -> {
                        quantScale = 1.0f / 127.5f
                        quantZeroPoint = 0
                        hasValidQuantParams = false
                    }
                }
                val bytesPerCh = if (inputDataType == DataType.FLOAT32) 4 else 1
                inputBuffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * bytesPerCh)
                    .order(ByteOrder.nativeOrder())

                val maxDet = layout.maxDetections
                val boxesBuf = Array(1) { Array(maxDet) { FloatArray(4) } }
                val vecABuf = Array(1) { FloatArray(maxDet) }
                val vecBBuf = Array(1) { FloatArray(maxDet) }
                val outputsMap = HashMap<Int, Any>()
                outputsMap[layout.boxesIndex] = boxesBuf

                if (layout.classesIndex != null && layout.scoresIndex != null) {
                    outputsMap[layout.classesIndex] = vecABuf
                    outputsMap[layout.scoresIndex] = vecBBuf
                } else {
                    val pair = requireNotNull(layout.ambiguousVectorPair)
                    outputsMap[pair.first] = vecABuf
                    outputsMap[pair.second] = vecBBuf
                }

                var countFloatBuf: FloatArray? = null
                var countIntBuf: IntArray? = null
                if (layout.countIndex != null) {
                    val countSpec = specs.firstOrNull { it.index == layout.countIndex }
                    if (countSpec?.dataType == DataType.INT32) {
                        countIntBuf = IntArray(1)
                        outputsMap[layout.countIndex] = countIntBuf
                    } else {
                        countFloatBuf = FloatArray(1)
                        outputsMap[layout.countIndex] = countFloatBuf
                    }
                }

                for (extra in layout.extraOutputs) {
                    val numBytes = interp.getOutputTensor(extra.index).numBytes()
                    outputsMap[extra.index] = ByteBuffer.allocateDirect(numBytes.coerceAtLeast(1))
                        .order(ByteOrder.nativeOrder())
                }

                outBoxes = boxesBuf
                outVecA = vecABuf
                outVecB = vecBBuf
                outCountFloat = countFloatBuf
                outCountInt = countIntBuf
                reusableOutputs = outputsMap
                outputLayout = layout
                latchedFirstIsClasses = null

                interpreter = interp
                modelLoaded = true
                backendName = "TFLite (${modelFile.name}, ${inputWidth}x${inputHeight})"
            } else {
                interp.close()
                backendName = "MotionGate (modelo TFLite incompativel)"
            }
        }.onFailure {
            clearRuntimeState()
            backendName = "MotionGate (erro ao carregar TFLite)"
        }
    }

    @Synchronized
    override fun classifyRgb(
        argbPixels: IntArray,
        width: Int,
        height: Int,
        minConfidence: Float
    ): List<AiDetection> {
        val interp = interpreter ?: return emptyList()
        val buf = inputBuffer ?: return emptyList()
        val layout = outputLayout ?: return emptyList()
        val vecA = outVecA ?: return emptyList()
        val vecB = outVecB ?: return emptyList()
        val outputs = reusableOutputs ?: return emptyList()
        if (width <= 0 || height <= 0 || argbPixels.size < width * height) return emptyList()

        fillInputBuffer(buf, argbPixels, width, height)
        outCountFloat?.fill(0f)
        outCountInt?.fill(0)
        for (value in outputs.values) {
            if (value is ByteBuffer) {
                value.clear()
            }
        }

        return runCatching {
            interp.runForMultipleInputsOutputs(arrayOf(buf), outputs)

            val rawCount = when {
                outCountInt != null -> outCountInt!![0]
                outCountFloat != null -> {
                    val c = outCountFloat!![0]
                    if (c.isFinite()) round(c).toInt() else layout.maxDetections
                }
                else -> layout.maxDetections
            }
            val validCount = rawCount.coerceIn(0, layout.maxDetections)
            if (validCount == 0) return@runCatching emptyList()

            val classes: FloatArray
            val scores: FloatArray
            if (layout.classesIndex != null && layout.scoresIndex != null) {
                classes = vecA[0]
                scores = vecB[0]
            } else {
                val inferred = disambiguateVectorOrder(vecA[0], vecB[0], validCount)
                if (inferred != null) {
                    latchedFirstIsClasses = inferred
                }
                val firstIsClasses = inferred ?: latchedFirstIsClasses ?: (layout.boxesIndex == 0)
                if (firstIsClasses) {
                    classes = vecA[0]
                    scores = vecB[0]
                } else {
                    classes = vecB[0]
                    scores = vecA[0]
                }
            }

            val result = ArrayList<AiDetection>()
            for (i in 0 until validCount) {
                val score = scores[i]
                if (!score.isFinite() || score < minConfidence) continue
                val rawClass = classes[i]
                if (!rawClass.isFinite()) continue
                val classIdx = round(rawClass).toInt()
                val rawLabel = resolveLabel(classIdx, labels) ?: continue
                val normalized = EdgeAiClassifier.normalizeCocoLabel(rawLabel) ?: continue
                result += AiDetection(label = normalized, rawLabel = rawLabel, score = score)
            }
            result.sortedByDescending { it.score }
        }.getOrDefault(emptyList())
    }

    private fun fillInputBuffer(buf: ByteBuffer, argb: IntArray, srcW: Int, srcH: Int) {
        buf.clear()
        val scale = quantScale
        val zp = quantZeroPoint
        val validQp = hasValidQuantParams
        for (y in 0 until inputHeight) {
            val sy = (y * srcH) / inputHeight
            val rowOff = sy * srcW
            for (x in 0 until inputWidth) {
                val sx = (x * srcW) / inputWidth
                val px = argb[rowOff + sx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                when (inputDataType) {
                    DataType.FLOAT32 -> {
                        buf.putFloat((r - 127.5f) / 127.5f)
                        buf.putFloat((g - 127.5f) / 127.5f)
                        buf.putFloat((b - 127.5f) / 127.5f)
                    }
                    DataType.INT8 -> {
                        if (validQp) {
                            buf.put(quantizeInt8Channel(r, scale, zp))
                            buf.put(quantizeInt8Channel(g, scale, zp))
                            buf.put(quantizeInt8Channel(b, scale, zp))
                        } else {
                            buf.put(((r - 128).coerceIn(-128, 127)).toByte())
                            buf.put(((g - 128).coerceIn(-128, 127)).toByte())
                            buf.put(((b - 128).coerceIn(-128, 127)).toByte())
                        }
                    }
                    else -> {
                        buf.put(r.toByte())
                        buf.put(g.toByte())
                        buf.put(b.toByte())
                    }
                }
            }
        }
        buf.rewind()
    }

    private fun clearRuntimeState() {
        runCatching { interpreter?.close() }
        interpreter = null
        inputBuffer = null
        outputLayout = null
        outBoxes = null
        outVecA = null
        outVecB = null
        outCountFloat = null
        outCountInt = null
        reusableOutputs = null
        latchedFirstIsClasses = null
        modelLoaded = false
    }

    @Synchronized
    override fun close() {
        closed = true
        clearRuntimeState()
    }

    companion object {
        const val MAX_SUPPORTED_DETECTIONS = 2048

        private val CLASS_TOKENS = setOf("class", "classes", "category", "categories", "label", "labels", "cls")
        private val SCORE_TOKENS = setOf("score", "scores", "confidence", "confidences", "prob", "probs", "probability")
        private val CAMEL_BOUNDARY_REGEX = Regex("([a-z0-9])([A-Z])")
        private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")

        data class ParsedLabels(
            val labels: List<String>,
            val strippedLeadingBackground: Boolean
        )

        data class TensorSpec(
            val index: Int,
            val name: String,
            val shape: IntArray,
            val dataType: DataType
        )

        data class OutputLayout(
            val boxesIndex: Int,
            val classesIndex: Int?,
            val scoresIndex: Int?,
            val ambiguousVectorPair: Pair<Int, Int>?,
            val countIndex: Int?,
            val maxDetections: Int,
            val extraOutputs: List<TensorSpec>
        )

        /**
         * Mapa MSCOCO de 90 classes usado por modelos TensorFlow SSD/EfficientDet.
         * Preserva as 10 lacunas oficiais (`???`): 11, 25, 28, 29, 44, 65, 67, 68, 70 e 82.
         */
        val DEFAULT_COCO_LABELS: List<String> = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
            "fire hydrant", "???", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep",
            "cow", "elephant", "bear", "zebra", "giraffe", "???", "backpack", "umbrella", "???", "???",
            "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove",
            "skateboard", "surfboard", "tennis racket", "bottle", "???", "wine glass", "cup", "fork", "knife", "spoon",
            "bowl", "banana", "apple", "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut",
            "cake", "chair", "couch", "potted plant", "bed", "???", "dining table", "???", "???", "toilet",
            "???", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster",
            "sink", "refrigerator", "???", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
        )

        fun parseLabelLines(lines: List<String>): ParsedLabels {
            // Preserve internal blank lines (some COCO exports use blank lines as gaps)
            val cleaned = lines
                .map { it.removePrefix("\uFEFF").trim() }
                .dropLastWhile { it.isEmpty() }
            if (cleaned.isEmpty()) return ParsedLabels(emptyList(), strippedLeadingBackground = false)
            val first = cleaned.first().lowercase()
            val hasLeadingBackground = first == "???" || first == "background" || first == "__background__"
            val normalizedLabels = if (hasLeadingBackground) cleaned.drop(1) else cleaned
            return ParsedLabels(labels = normalizedLabels, strippedLeadingBackground = hasLeadingBackground)
        }

        fun resolveLabel(
            classIdx: Int,
            labels: List<String> = DEFAULT_COCO_LABELS
        ): String? {
            if (classIdx < 0) return null
            val raw = labels.getOrNull(classIdx) ?: return null
            val trimmed = raw.removePrefix("\uFEFF").trim()
            if (trimmed.isEmpty()) return null
            val lower = trimmed.lowercase()
            if (lower == "???" || lower == "background" || lower == "__background__") {
                return null
            }
            return trimmed
        }

        fun resolveOutputLayout(specs: List<TensorSpec>): OutputLayout? {
            if (specs.size < 3) return null
            val boxesSpec = specs.firstOrNull { spec ->
                spec.shape.size == 3 &&
                    spec.shape[0] == 1 &&
                    spec.shape[1] in 1..MAX_SUPPORTED_DETECTIONS &&
                    spec.shape[2] == 4 &&
                    spec.dataType == DataType.FLOAT32
            } ?: return null

            val maxDet = boxesSpec.shape[1]
            val vectors = specs
                .filter { spec ->
                    spec.index != boxesSpec.index &&
                        spec.shape.size == 2 &&
                        spec.shape[0] == 1 &&
                        spec.shape[1] == maxDet &&
                        spec.dataType == DataType.FLOAT32
                }
                .sortedBy { it.index }
            if (vectors.size < 2) return null

            val countSpec = specs.firstOrNull { spec ->
                spec.index != boxesSpec.index &&
                    spec.shape.size == 1 &&
                    spec.shape[0] == 1 &&
                    (spec.dataType == DataType.FLOAT32 || spec.dataType == DataType.INT32)
            }

            val classMatches = vectors.filter { spec -> hasRoleToken(spec.name, CLASS_TOKENS) }
            val scoreMatches = vectors.filter { spec -> hasRoleToken(spec.name, SCORE_TOKENS) }

            var classesIdx: Int? = null
            var scoresIdx: Int? = null
            var ambiguousPair: Pair<Int, Int>? = null

            val matchedClass = classMatches.firstOrNull()
            val matchedScore = scoreMatches.firstOrNull { it.index != matchedClass?.index }

            when {
                matchedClass != null && matchedScore != null -> {
                    classesIdx = matchedClass.index
                    scoresIdx = matchedScore.index
                }
                matchedClass != null && vectors.size == 2 -> {
                    classesIdx = matchedClass.index
                    scoresIdx = vectors.first { it.index != matchedClass.index }.index
                }
                scoreMatches.isNotEmpty() && vectors.size == 2 -> {
                    scoresIdx = scoreMatches.first().index
                    classesIdx = vectors.first { it.index != scoresIdx }.index
                }
                else -> {
                    ambiguousPair = vectors[0].index to vectors[1].index
                }
            }

            val assigned = HashSet<Int>().apply {
                add(boxesSpec.index)
                countSpec?.let { add(it.index) }
                classesIdx?.let { add(it) }
                scoresIdx?.let { add(it) }
                ambiguousPair?.let {
                    add(it.first)
                    add(it.second)
                }
            }
            val extras = specs.filter { it.index !in assigned }

            return OutputLayout(
                boxesIndex = boxesSpec.index,
                classesIndex = classesIdx,
                scoresIndex = scoresIdx,
                ambiguousVectorPair = ambiguousPair,
                countIndex = countSpec?.index,
                maxDetections = maxDet,
                extraOutputs = extras
            )
        }

        private fun hasRoleToken(name: String, targetTokens: Set<String>): Boolean {
            if (name.isBlank()) return false
            val spaced = CAMEL_BOUNDARY_REGEX.replace(name, "$1_$2").lowercase()
            return TOKEN_SPLIT_REGEX.split(spaced).any { token -> token in targetTokens }
        }

        /**
         * Determina se `first` corresponde às classes (`true`) ou aos scores (`false`),
         * ou retorna `null` quando os dados observados são genuinamente ambíguos.
         */
        fun disambiguateVectorOrder(
            first: FloatArray,
            second: FloatArray,
            validCount: Int = minOf(first.size, second.size)
        ): Boolean? {
            val n = validCount.coerceIn(0, minOf(first.size, second.size))
            if (n == 0) return null

            val firstStats = inspectVector(first, n)
            val secondStats = inspectVector(second, n)

            // Regra 1: valores inteiros > 1 indicam IDs de classe
            if (firstStats.hasIntegralAboveOne && secondStats.allInScoreRange) return true
            if (secondStats.hasIntegralAboveOne && firstStats.allInScoreRange) return false

            // Regra 2: valores fracionários em (0, 1) indicam scores
            if (firstStats.hasFractionalInUnit && secondStats.allNonNegativeIntegral) return false
            if (secondStats.hasFractionalInUnit && firstStats.allNonNegativeIntegral) return true

            // Regra 3: empate {0, 1} — só desempata se AMBOS tiverem 1.0f e apenas um for não-crescente
            if (firstStats.allBinaryUnit && secondStats.allBinaryUnit) {
                val bothHaveOne = firstStats.hasOne && secondStats.hasOne
                if (bothHaveOne) {
                    val firstScoreLike = firstStats.firstFiniteValue != null &&
                        firstStats.firstFiniteValue >= 0.5f &&
                        firstStats.nonIncreasing
                    val secondScoreLike = secondStats.firstFiniteValue != null &&
                        secondStats.firstFiniteValue >= 0.5f &&
                        secondStats.nonIncreasing
                    if (firstScoreLike && !secondScoreLike) return false
                    if (secondScoreLike && !firstScoreLike) return true
                }
                return null
            }

            return null
        }

        fun selectClassesAndScores(
            first: FloatArray,
            second: FloatArray,
            validCount: Int = minOf(first.size, second.size),
            preferredFirstIsClasses: Boolean = true
        ): Pair<FloatArray, FloatArray> {
            val firstIsClasses = disambiguateVectorOrder(first, second, validCount) ?: preferredFirstIsClasses
            return if (firstIsClasses) first to second else second to first
        }

        private data class VectorStats(
            val hasIntegralAboveOne: Boolean,
            val hasFractionalInUnit: Boolean,
            val allInScoreRange: Boolean,
            val allNonNegativeIntegral: Boolean,
            val allBinaryUnit: Boolean,
            val hasOne: Boolean,
            val nonIncreasing: Boolean,
            val firstFiniteValue: Float?
        )

        private fun inspectVector(arr: FloatArray, n: Int): VectorStats {
            var hasIntegralAboveOne = false
            var hasFractionalInUnit = false
            var allInScoreRange = true
            var allNonNegativeIntegral = true
            var allBinaryUnit = true
            var hasOne = false
            var nonIncreasing = true
            var firstFinite: Float? = null
            var prevFinite: Float? = null
            var seenFinite = false

            for (i in 0 until n) {
                val v = arr[i]
                if (!v.isFinite()) {
                    allInScoreRange = false
                    allNonNegativeIntegral = false
                    allBinaryUnit = false
                    continue
                }
                seenFinite = true
                if (firstFinite == null) firstFinite = v
                if (prevFinite != null && v > prevFinite + 1e-4f) {
                    nonIncreasing = false
                }
                prevFinite = v

                val nearest = round(v)
                val isIntegral = abs(v - nearest) <= 1e-3f
                if (v < -0.001f || v > 1.001f) {
                    allInScoreRange = false
                }
                if (!isIntegral || v < -0.001f) {
                    allNonNegativeIntegral = false
                }
                if (isIntegral && v > 1.001f) {
                    hasIntegralAboveOne = true
                }
                if (!isIntegral && v > 0.001f && v < 0.999f) {
                    hasFractionalInUnit = true
                }
                if (!(isIntegral && (nearest == 0f || nearest == 1f))) {
                    allBinaryUnit = false
                } else if (nearest == 1f) {
                    hasOne = true
                }
            }

            return VectorStats(
                hasIntegralAboveOne = hasIntegralAboveOne,
                hasFractionalInUnit = hasFractionalInUnit,
                allInScoreRange = seenFinite && allInScoreRange,
                allNonNegativeIntegral = seenFinite && allNonNegativeIntegral,
                allBinaryUnit = seenFinite && allBinaryUnit,
                hasOne = hasOne,
                nonIncreasing = seenFinite && nonIncreasing,
                firstFiniteValue = firstFinite
            )
        }

        fun quantizeInt8Channel(channel: Int, scale: Float, zeroPoint: Int): Byte {
            val c = channel.coerceIn(0, 255)
            if (!scale.isFinite() || scale <= 0f || zeroPoint !in -128..127) {
                return (c - 128).coerceIn(-128, 127).toByte()
            }
            val minReal = (-128 - zeroPoint) * scale
            val maxReal = (127 - zeroPoint) * scale
            val real = when {
                minReal >= -0.05f && maxReal <= 1.25f -> c / 255.0f
                minReal <= -0.5f && maxReal <= 1.5f -> (c - 127.5f) / 127.5f
                minReal >= -5.0f && maxReal >= 200.0f -> c.toFloat()
                else -> minReal + (c / 255.0f) * (maxReal - minReal)
            }
            return (round(real / scale).toInt() + zeroPoint).coerceIn(-128, 127).toByte()
        }
    }
}
