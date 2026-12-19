package com.celpoint.app.camera

import android.content.Context
import com.celpoint.feature.camera.AiDetection
import com.celpoint.feature.camera.EdgeAiClassifier
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Detector TFLite local sem Google Play Services.
 * Valida shapes/tipos de entrada e saída no carregamento para evitar silenciar eventos
 * caso o modelo seja incompatível, normaliza labels 0-indexed/1-indexed (`???`/`background`)
 * e reutiliza ByteBuffer direto único sob `@Synchronized`.
 */
class TfliteObjectDetector(context: Context) : EdgeAiClassifier {

    private var interpreter: Interpreter? = null
    private var inputWidth = 300
    private var inputHeight = 300
    private var inputDataType: DataType = DataType.UINT8
    private var quantScale = 1.0f / 127.5f
    private var quantZeroPoint = 128
    private var inputBuffer: ByteBuffer? = null
    private var labels: List<String> = DEFAULT_COCO_LABELS
    private var oneIndexedBackground = false

    override var backendName: String = "MotionGate (sem detect.tflite)"
        private set

    override var modelLoaded: Boolean = false
        private set

    fun requiredWidth(): Int = inputWidth
    fun requiredHeight(): Int = inputHeight

    init {
        loadModel(context)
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
            ?: return

        val labelFile = File(modelFile.parentFile, "labels.txt")
        if (labelFile.exists() && labelFile.isFile) {
            val loadedLabels = runCatching {
                labelFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
            }.getOrNull()
            if (!loadedLabels.isNullOrEmpty()) {
                val first = loadedLabels.first().lowercase()
                oneIndexedBackground = (first == "???" || first == "background" || first == "__background__")
                labels = loadedLabels
            }
        }

        runCatching {
            val options = Interpreter.Options().apply {
                setNumThreads(2)
            }
            val interp = Interpreter(modelFile, options)
            val inTensor = interp.getInputTensor(0)
            val shape = inTensor.shape() // esperado: [1, H, W, 3]
            val supportedInType = inTensor.dataType() in setOf(DataType.UINT8, DataType.INT8, DataType.FLOAT32)
            val validOutputs = interp.outputTensorCount >= 3 &&
                isDetectionOutputsValid(interp)

            if (shape.size == 4 && shape[3] == 3 && supportedInType && validOutputs) {
                inputHeight = shape[1].coerceIn(64, 1024)
                inputWidth = shape[2].coerceIn(64, 1024)
                inputDataType = inTensor.dataType()
                val qp = inTensor.quantizationParams()
                if (qp != null && qp.scale > 0f) {
                    quantScale = qp.scale
                    quantZeroPoint = qp.zeroPoint
                }
                val bytesPerCh = if (inputDataType == DataType.FLOAT32) 4 else 1
                inputBuffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * bytesPerCh)
                    .order(ByteOrder.nativeOrder())
                interpreter = interp
                modelLoaded = true
                backendName = "TFLite (${modelFile.name}, ${inputWidth}x${inputHeight})"
            } else {
                interp.close()
                backendName = "MotionGate (modelo TFLite incompativel)"
            }
        }.onFailure {
            interpreter = null
            modelLoaded = false
            inputBuffer = null
            backendName = "MotionGate (erro ao carregar TFLite)"
        }
    }

    private fun isDetectionOutputsValid(interp: Interpreter): Boolean {
        val boxes = interp.getOutputTensor(0)
        val classes = interp.getOutputTensor(1)
        val scores = interp.getOutputTensor(2)
        return boxes.shape().size == 3 &&
            boxes.shape()[2] == 4 &&
            boxes.dataType() == DataType.FLOAT32 &&
            classes.shape().size == 2 &&
            classes.dataType() == DataType.FLOAT32 &&
            scores.shape().size == 2 &&
            scores.dataType() == DataType.FLOAT32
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
        if (width <= 0 || height <= 0 || argbPixels.size < width * height) return emptyList()

        fillInputBuffer(buf, argbPixels, width, height)
        val boxesShape = interp.getOutputTensor(0).shape()
        val maxDetections = boxesShape[1].coerceIn(1, 100)

        val boxes = Array(1) { Array(maxDetections) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(maxDetections) }
        val scores = Array(1) { FloatArray(maxDetections) }
        val outputs = HashMap<Int, Any>().apply {
            put(0, boxes)
            put(1, classes)
            put(2, scores)
            if (interp.outputTensorCount >= 4) {
                put(3, FloatArray(1))
            }
        }

        return runCatching {
            interp.runForMultipleInputsOutputs(arrayOf(buf), outputs)
            val result = ArrayList<AiDetection>()
            for (i in 0 until maxDetections) {
                val score = scores[0][i]
                if (score < minConfidence) continue
                val classIdx = classes[0][i].toInt()
                val rawLabel = resolveLabel(classIdx) ?: continue
                val normalized = EdgeAiClassifier.normalizeCocoLabel(rawLabel) ?: continue
                result += AiDetection(label = normalized, rawLabel = rawLabel, score = score)
            }
            result.sortedByDescending { it.score }
        }.getOrDefault(emptyList())
    }

    private fun resolveLabel(classIdx: Int): String? {
        if (classIdx < 0) return null
        val fromList = labels.getOrNull(classIdx)
        if (fromList != null) {
            if (fromList == "???" || fromList.equals("background", ignoreCase = true)) {
                return null
            }
            return fromList
        }
        return if (oneIndexedBackground) {
            DEFAULT_COCO_LABELS.getOrNull(classIdx - 1)
        } else {
            DEFAULT_COCO_LABELS.getOrNull(classIdx)
        }
    }

    private fun fillInputBuffer(buf: ByteBuffer, argb: IntArray, srcW: Int, srcH: Int) {
        buf.clear()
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
                        buf.put(((r - 128).coerceIn(-128, 127)).toByte())
                        buf.put(((g - 128).coerceIn(-128, 127)).toByte())
                        buf.put(((b - 128).coerceIn(-128, 127)).toByte())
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

    @Synchronized
    override fun close() {
        runCatching { interpreter?.close() }
        interpreter = null
        inputBuffer = null
        modelLoaded = false
    }

    companion object {
        private val DEFAULT_COCO_LABELS = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
            "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
            "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
            "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
            "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
            "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
            "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
            "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
        )
    }
}
