package com.celpoint.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.celpoint.core.common.model.CameraConfig
import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraRecordingState
import com.celpoint.core.common.model.ThermalLevel
import com.celpoint.feature.camera.AdaptiveMotionDetector
import com.celpoint.feature.camera.CameraMediaRepository
import com.celpoint.feature.camera.H264PreBufferRing
import com.celpoint.feature.camera.MotionMask
import com.celpoint.feature.camera.RecordingStateMachine
import com.celpoint.feature.camera.RtspTcpServer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Helpers YUV_420_888 eficientes com suporte explícito a `KEY_STRIDE`/`KEY_SLICE_HEIGHT`
 * e rotação de JPEG para snapshots.
 */
object YuvFrameHelper {
    fun fillLumaGrid(image: ImageProxy, gridW: Int, gridH: Int, out: FloatArray) {
        val yPlane = image.planes[0]
        val yBuf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride
        val srcW = image.width
        val srcH = image.height
        var dst = 0
        for (gy in 0 until gridH) {
            val sy = (gy * srcH) / gridH
            val base = sy * rowStride
            for (gx in 0 until gridW) {
                val sx = (gx * srcW) / gridW
                out[dst++] = (yBuf.get(base + sx * pixelStride).toInt() and 0xFF).toFloat()
            }
        }
    }

    fun fillYuv420WithStride(
        image: ImageProxy,
        dstW: Int,
        dstH: Int,
        stride: Int,
        sliceHeight: Int,
        semiPlanar: Boolean,
        out: ByteArray
    ): Int {
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        return fillYuv420PlanesWithStride(
            srcW = image.width,
            srcH = image.height,
            yBuf = yP.buffer,
            yRs = yP.rowStride,
            yPs = yP.pixelStride,
            uBuf = uP.buffer,
            uRs = uP.rowStride,
            uPs = uP.pixelStride,
            vBuf = vP.buffer,
            vRs = vP.rowStride,
            vPs = vP.pixelStride,
            dstW = dstW,
            dstH = dstH,
            stride = stride,
            sliceHeight = sliceHeight,
            semiPlanar = semiPlanar,
            out = out
        )
    }

    fun fillYuv420PlanesWithStride(
        srcW: Int,
        srcH: Int,
        yBuf: ByteBuffer,
        yRs: Int,
        yPs: Int,
        uBuf: ByteBuffer,
        uRs: Int,
        uPs: Int,
        vBuf: ByteBuffer,
        vRs: Int,
        vPs: Int,
        dstW: Int,
        dstH: Int,
        stride: Int,
        sliceHeight: Int,
        semiPlanar: Boolean,
        out: ByteArray
    ): Int {
        val effStride = stride.coerceAtLeast(dstW)
        val effSlice = sliceHeight.coerceAtLeast(dstH)

        if (srcW == dstW && srcH == dstH && yPs == 1) {
            val yDup = yBuf.duplicate()
            for (j in 0 until dstH) {
                yDup.position(j * yRs)
                yDup.get(out, j * effStride, dstW)
            }
        } else {
            for (j in 0 until dstH) {
                val sy = (j.toLong() * srcH / dstH).toInt().coerceIn(0, srcH - 1)
                val srcRow = sy * yRs
                val dstRow = j * effStride
                for (i in 0 until dstW) {
                    val sx = (i.toLong() * srcW / dstW).toInt().coerceIn(0, srcW - 1)
                    out[dstRow + i] = yBuf.get(srcRow + sx * yPs)
                }
            }
        }

        val cW = dstW / 2
        val cH = dstH / 2
        val srcCW = srcW / 2
        val srcCH = srcH / 2
        val uvStart = effStride * effSlice

        if (semiPlanar) {
            for (j in 0 until cH) {
                val sy = (j.toLong() * srcCH / cH).toInt().coerceIn(0, srcCH - 1)
                val ub = sy * uRs
                val vb = sy * vRs
                val dstRow = uvStart + j * effStride
                for (i in 0 until cW) {
                    val sx = (i.toLong() * srcCW / cW).toInt().coerceIn(0, srcCW - 1)
                    out[dstRow + i * 2] = uBuf.get(ub + sx * uPs)
                    out[dstRow + i * 2 + 1] = vBuf.get(vb + sx * vPs)
                }
            }
            return uvStart + effStride * (effSlice / 2)
        } else {
            val uStride = (effStride / 2).coerceAtLeast(cW)
            val vStart = uvStart + uStride * (effSlice / 2)
            if (srcW == dstW && srcH == dstH && uPs == 1 && vPs == 1) {
                val uDup = uBuf.duplicate()
                val vDup = vBuf.duplicate()
                for (j in 0 until cH) {
                    uDup.position(j * uRs)
                    uDup.get(out, uvStart + j * uStride, cW)
                    vDup.position(j * vRs)
                    vDup.get(out, vStart + j * uStride, cW)
                }
            } else {
                for (j in 0 until cH) {
                    val sy = (j.toLong() * srcCH / cH).toInt().coerceIn(0, srcCH - 1)
                    val ub = sy * uRs
                    val vb = sy * vRs
                    val dstURow = uvStart + j * uStride
                    val dstVRow = vStart + j * uStride
                    for (i in 0 until cW) {
                        val sx = (i.toLong() * srcCW / cW).toInt().coerceIn(0, srcCW - 1)
                        out[dstURow + i] = uBuf.get(ub + sx * uPs)
                        out[dstVRow + i] = vBuf.get(vb + sx * vPs)
                    }
                }
            }
            return vStart + uStride * (effSlice / 2)
        }
    }

    /**
     * Copia frames `YUV_420_888` diretamente para o `Image` retornado por `MediaCodec.getInputImage()`
     * (`COLOR_FormatYUV420Flexible`), usando cópia por linha sem alocação quando `pixelStride == 1`.
     */
    fun fillMediaImageYuv420(src: ImageProxy, dst: Image): Int {
        val srcW = src.width
        val srcH = src.height
        val dstW = dst.width
        val dstH = dst.height
        for (p in 0 until 3) {
            val sp = src.planes[p]
            val dp = dst.planes[p]
            val pwSrc = if (p == 0) srcW else srcW / 2
            val phSrc = if (p == 0) srcH else srcH / 2
            val pwDst = if (p == 0) dstW else dstW / 2
            val phDst = if (p == 0) dstH else dstH / 2
            copyPlane(
                srcBuf = sp.buffer,
                srcW = pwSrc,
                srcH = phSrc,
                srcRs = sp.rowStride,
                srcPs = sp.pixelStride,
                dstBuf = dp.buffer,
                dstW = pwDst,
                dstH = phDst,
                dstRs = dp.rowStride,
                dstPs = dp.pixelStride
            )
        }
        return dstW * dstH * 3 / 2
    }

    private fun copyPlane(
        srcBuf: ByteBuffer,
        srcW: Int,
        srcH: Int,
        srcRs: Int,
        srcPs: Int,
        dstBuf: ByteBuffer,
        dstW: Int,
        dstH: Int,
        dstRs: Int,
        dstPs: Int
    ) {
        if (srcW == dstW && srcH == dstH && srcPs == 1 && dstPs == 1) {
            val sDup = srcBuf.duplicate()
            val dDup = dstBuf.duplicate()
            for (j in 0 until dstH) {
                val sp = j * srcRs
                sDup.limit(sp + dstW)
                sDup.position(sp)
                dDup.clear()
                dDup.position(j * dstRs)
                dDup.put(sDup)
            }
            return
        }
        for (j in 0 until dstH) {
            val sy = (j.toLong() * srcH / dstH).toInt().coerceIn(0, srcH - 1)
            val sRow = sy * srcRs
            val dRow = j * dstRs
            for (i in 0 until dstW) {
                val sx = (i.toLong() * srcW / dstW).toInt().coerceIn(0, srcW - 1)
                dstBuf.put(dRow + i * dstPs, srcBuf.get(sRow + sx * srcPs))
            }
        }
    }

    fun mapRotatedSourceCoord(
        dstX: Int,
        dstY: Int,
        dstW: Int,
        dstH: Int,
        srcW: Int,
        srcH: Int,
        rotationDegrees: Int
    ): Pair<Int, Int> {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val (sxRaw, syRaw) = when (rot) {
            90 -> {
                val sx = (dstY.toLong() * srcW / dstH).toInt()
                val sy = srcH - 1 - (dstX.toLong() * srcH / dstW).toInt()
                sx to sy
            }
            180 -> {
                val sx = srcW - 1 - (dstX.toLong() * srcW / dstW).toInt()
                val sy = srcH - 1 - (dstY.toLong() * srcH / dstH).toInt()
                sx to sy
            }
            270 -> {
                val sx = srcW - 1 - (dstY.toLong() * srcW / dstH).toInt()
                val sy = (dstX.toLong() * srcH / dstW).toInt()
                sx to sy
            }
            else -> {
                val sx = (dstX.toLong() * srcW / dstW).toInt()
                val sy = (dstY.toLong() * srcH / dstH).toInt()
                sx to sy
            }
        }
        return sxRaw.coerceIn(0, srcW - 1) to syRaw.coerceIn(0, srcH - 1)
    }

    /**
     * Helper puro para testes unitários de layout/stride YUV.
     */
    fun writeSolidYuv420ForTest(
        yVal: Byte,
        uVal: Byte,
        vVal: Byte,
        dstW: Int,
        dstH: Int,
        stride: Int,
        sliceHeight: Int,
        semiPlanar: Boolean
    ): Pair<ByteArray, Int> {
        val effStride = stride.coerceAtLeast(dstW)
        val effSlice = sliceHeight.coerceAtLeast(dstH)
        val out = ByteArray(effStride * effSlice * 3 / 2)
        for (j in 0 until dstH) {
            val dstRow = j * effStride
            for (i in 0 until dstW) out[dstRow + i] = yVal
        }
        val cW = dstW / 2
        val cH = dstH / 2
        val uvStart = effStride * effSlice
        return if (semiPlanar) {
            for (j in 0 until cH) {
                val dstRow = uvStart + j * effStride
                for (i in 0 until cW) {
                    out[dstRow + i * 2] = uVal
                    out[dstRow + i * 2 + 1] = vVal
                }
            }
            out to (uvStart + effStride * (effSlice / 2))
        } else {
            val uStride = (effStride / 2).coerceAtLeast(cW)
            val vStart = uvStart + uStride * (effSlice / 2)
            for (j in 0 until cH) {
                val uRow = uvStart + j * uStride
                val vRow = vStart + j * uStride
                for (i in 0 until cW) {
                    out[uRow + i] = uVal
                    out[vRow + i] = vVal
                }
            }
            out to (vStart + uStride * (effSlice / 2))
        }
    }

    fun toArgbScaled(
        image: ImageProxy,
        dstW: Int,
        dstH: Int,
        rotationDegrees: Int = 0
    ): IntArray {
        val srcW = image.width
        val srcH = image.height
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yBuf = yP.buffer; val yRs = yP.rowStride; val yPs = yP.pixelStride
        val uBuf = uP.buffer; val uRs = uP.rowStride; val uPs = uP.pixelStride
        val vBuf = vP.buffer; val vRs = vP.rowStride; val vPs = vP.pixelStride

        val out = IntArray(dstW * dstH)
        var pos = 0
        for (y in 0 until dstH) {
            for (x in 0 until dstW) {
                val (sx, sy) = mapRotatedSourceCoord(x, y, dstW, dstH, srcW, srcH, rotationDegrees)
                val yVal = yBuf.get(sy * yRs + sx * yPs).toInt() and 0xFF
                val cy = sy ushr 1
                val cx = sx ushr 1
                val uVal = (uBuf.get(cy * uRs + cx * uPs).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(cy * vRs + cx * vPs).toInt() and 0xFF) - 128
                val r = (yVal + (1.370705f * vVal)).toInt().coerceIn(0, 255)
                val g = (yVal - (0.337633f * uVal) - (0.698001f * vVal)).toInt().coerceIn(0, 255)
                val b = (yVal + (1.732446f * uVal)).toInt().coerceIn(0, 255)
                out[pos++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Converte e rotaciona diretamente planos `YUV_420_888` para NV21 (`V` antes de `U`),
     * evitando o ciclo NV21 -> JPEG -> Bitmap -> Bitmap rotacionado -> JPEG.
     */
    fun fillRotatedNv21Planes(
        srcW: Int,
        srcH: Int,
        yBuf: ByteBuffer,
        yRs: Int,
        yPs: Int,
        uBuf: ByteBuffer,
        uRs: Int,
        uPs: Int,
        vBuf: ByteBuffer,
        vRs: Int,
        vPs: Int,
        rotationDegrees: Int,
        outNv21: ByteArray
    ): Pair<Int, Int> {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val swapDims = rot == 90 || rot == 270
        val dstW = if (swapDims) srcH else srcW
        val dstH = if (swapDims) srcW else srcH

        if (rot == 0 && yPs == 1) {
            val yDup = yBuf.duplicate()
            for (row in 0 until dstH) {
                yDup.position(row * yRs)
                yDup.get(outNv21, row * dstW, dstW)
            }
        } else {
            var pos = 0
            for (y in 0 until dstH) {
                for (x in 0 until dstW) {
                    val (sx, sy) = mapRotatedSourceCoord(x, y, dstW, dstH, srcW, srcH, rot)
                    outNv21[pos++] = yBuf.get(sy * yRs + sx * yPs)
                }
            }
        }

        val uvStart = dstW * dstH
        val cW = dstW / 2
        val cH = dstH / 2
        if (rot == 0) {
            var pos = uvStart
            for (row in 0 until cH) {
                val vb = row * vRs
                val ub = row * uRs
                for (col in 0 until cW) {
                    outNv21[pos++] = vBuf.get(vb + col * vPs)
                    outNv21[pos++] = uBuf.get(ub + col * uPs)
                }
            }
        } else {
            val srcCW = srcW / 2
            val srcCH = srcH / 2
            var pos = uvStart
            for (cy in 0 until cH) {
                for (cx in 0 until cW) {
                    val (scx, scy) = mapRotatedSourceCoord(cx, cy, cW, cH, srcCW, srcCH, rot)
                    outNv21[pos++] = vBuf.get(scy * vRs + scx * vPs)
                    outNv21[pos++] = uBuf.get(scy * uRs + scx * uPs)
                }
            }
        }
        return dstW to dstH
    }

    fun toJpegBytes(
        image: ImageProxy,
        quality: Int = 78,
        reusableNv21: ByteArray? = null,
        rotationDegrees: Int = 0
    ): ByteArray? {
        val w = image.width
        val h = image.height
        val needed = w * h * 3 / 2
        val nv21 = if (reusableNv21 != null && reusableNv21.size == needed) reusableNv21 else ByteArray(needed)
        val yP = image.planes[0]; val uP = image.planes[1]; val vP = image.planes[2]
        val (dstW, dstH) = fillRotatedNv21Planes(
            srcW = w,
            srcH = h,
            yBuf = yP.buffer,
            yRs = yP.rowStride,
            yPs = yP.pixelStride,
            uBuf = uP.buffer,
            uRs = uP.rowStride,
            uPs = uP.pixelStride,
            vBuf = vP.buffer,
            vRs = vP.rowStride,
            vPs = vP.pixelStride,
            rotationDegrees = rotationDegrees,
            outNv21 = nv21
        )
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, dstW, dstH, null)
        val baos = ByteArrayOutputStream()
        if (!yuvImage.compressToJpeg(Rect(0, 0, dstW, dstH), quality, baos)) return null
        return baos.toByteArray()
    }
}

/**
 * Sessão única CameraX sincronizada por `pipelineLock`:
 * - Estágio 0 (< 2 ms): Detector EyeSpy + máscara ROI Simple-Motion-Cam
 * - Estágio 1 (sob demanda): TfliteObjectDetector no tamanho real do modelo
 * - Thermal CRITICAL libera hardware CameraX + MediaCodec até esfriar
 * - Fila H.264 alimentar RTSP desde `clientConnected` / falta de SPS/PPS (resolve chicken-and-egg)
 */
class AndroidCameraEngine(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val mediaRepo: CameraMediaRepository,
    private val rtspServerProvider: () -> RtspTcpServer,
    private val tflite: TfliteObjectDetector,
    private val onEventReady: (CameraEventRecord, ByteArray?) -> Unit,
    private val onEventUpdated: (CameraEventRecord) -> Unit = {},
    private val onLog: (String, String) -> Unit
) {
    private val pipelineLock = Any()
    private val encoderStartLock = Any()
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val motionDetector = AdaptiveMotionDetector()
    private val lumaGridBuffer = FloatArray(64 * 48)
    private var preBufferRing = H264PreBufferRing(maxDurationUs = 6_000_000L)
    private var reusableNv21: ByteArray? = null

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var boundCamera: Camera? = null

    private var observedCameraState: LiveData<CameraState>? = null
    private var cameraStateObserver: Observer<CameraState>? = null

    private var liveEncoder: LiveH264Encoder? = null
    private var timelapseWriter: TimelapseMp4Writer? = null
    private val bindGeneration = AtomicLong(0L)

    @Volatile
    private var activeClipMuxer: ClipMuxerSession? = null

    private var pendingEventMeta: PendingEventMeta? = null

    @Volatile
    private var config: CameraConfig = CameraConfig()

    @Volatile
    private var armed: Boolean = false

    @Volatile
    private var thermalLevel: ThermalLevel = ThermalLevel.NORMAL

    @Volatile
    private var lowLightActive: Boolean = false

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var cameraBoundForThermal: Boolean = false

    @Volatile
    private var lastRotationDegrees: Int = 0

    @Volatile
    private var lastMaskRotation: Int = -1

    @Volatile
    private var lastSnapshotJpeg: ByteArray? = null

    @Volatile
    private var lastSnapshotAtMs: Long = 0L

    @Volatile
    private var lastSnapshotDemandAtMs: Long = 0L

    @Volatile
    private var lastH264FeedAtMs: Long = 0L

    @Volatile
    private var lastTimelapseAtMs: Long = 0L

    @Volatile
    private var lastAiCheckAtMs: Long = 0L

    @Volatile
    private var lastRetentionAtMs: Long = 0L

    @Volatile
    private var lastSps: ByteArray? = null

    @Volatile
    private var lastPps: ByteArray? = null

    @Volatile
    private var lastCameraRecoveryAtMs: Long = 0L

    private val eventSeq = AtomicLong(0L)

    fun currentParameterSets(): Pair<ByteArray?, ByteArray?> = lastSps to lastPps

    private data class PendingEventMeta(
        val id: String,
        val timestampMs: Long,
        val type: String,
        val labels: List<String>,
        val confidence: Float,
        val snapshotFilename: String?
    )

    private val recordingFsm = RecordingStateMachine(
        sink = object : RecordingStateMachine.RecorderSink {
            override fun startTimelapse() = Unit

            override fun stopTimelapse() {
                timelapseWriter?.close()
                timelapseWriter = null
            }

            override fun startEventClip(reason: String) {
                val cfg = config
                if (!mediaRepo.hasRoomForNewRecording(cfg.storageCapBytes)) {
                    pendingEventMeta = null
                    onLog("WARN", "Armazenamento da camera cheio; alerta enviado, mas clipe MP4 descartado.")
                    return
                }
                val enc = liveEncoder ?: run {
                    pendingEventMeta = null
                    return
                }
                val now = System.currentTimeMillis()
                val seq = eventSeq.incrementAndGet()
                val clipName = "clip_${now}_${seq}.mp4"
                val finalFile = mediaRepo.resolveMediaFile("clip", clipName)
                val preSnap = if (cfg.preBufferSec > 0) {
                    val s = preBufferRing.snapshotFromKeyFrame()
                    H264PreBufferRing.Snapshot(
                        sps = s.sps ?: lastSps?.copyOf(),
                        pps = s.pps ?: lastPps?.copyOf(),
                        samples = s.samples
                    )
                } else {
                    H264PreBufferRing.Snapshot(lastSps?.copyOf(), lastPps?.copyOf(), emptyList())
                }
                val session = runCatching {
                    ClipMuxerSession(
                        finalFile = finalFile,
                        width = enc.width,
                        height = enc.height,
                        rotationDegrees = lastRotationDegrees,
                        preBuffer = preSnap
                    )
                }.getOrElse { err ->
                    pendingEventMeta = null
                    onLog("WARN", "Falha ao abrir clipe MP4: ${err.message}")
                    return
                }
                activeClipMuxer = session
            }

            override fun stopEventClip() {
                val muxer = activeClipMuxer ?: run {
                    pendingEventMeta = null
                    return
                }
                activeClipMuxer = null
                val meta = pendingEventMeta
                pendingEventMeta = null
                val finishResult = runCatching { muxer.finish() }
                    .onFailure { err -> onLog("WARN", "Falha ao finalizar clipe MP4: ${err.message}") }
                    .getOrNull() ?: return
                val (file, durSec) = finishResult
                if (file != null && meta != null) {
                    val updated = runCatching {
                        mediaRepo.updateEventClip(
                            eventId = meta.id,
                            clipFilename = file.name,
                            durationSec = durSec,
                            sizeBytes = file.length()
                        )
                    }.onFailure { err ->
                        onLog("WARN", "Falha ao atualizar metadados do clipe: ${err.message}")
                    }.getOrNull()
                    if (updated != null) {
                        onEventUpdated(updated)
                    }
                }
            }
        }
    )

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun recordingState(): CameraRecordingState = recordingFsm.state

    fun latestSnapshot(): ByteArray? {
        lastSnapshotDemandAtMs = System.currentTimeMillis()
        return lastSnapshotJpeg
    }

    fun protectedFilenames(): Set<String> = synchronized(pipelineLock) {
        val out = HashSet<String>()
        timelapseWriter?.activeTmpFilename()?.let { out.add(it) }
        activeClipMuxer?.tempFilename?.let { out.add(it) }
        activeClipMuxer?.targetFilename?.let { out.add(it) }
        out
    }

    /**
     * Fecha gravadores ativos e troca o diretório raiz de armazenamento atomicamente sob `pipelineLock`.
     */
    fun switchStorageRoot(updateRoot: () -> Unit) {
        synchronized(pipelineLock) {
            runCatching { timelapseWriter?.close() }
            timelapseWriter = null
            if (activeClipMuxer != null) {
                runCatching {
                    recordingFsm.updateEnvironment(active = false, armed = armed, thermalLevel = thermalLevel)
                }
                runCatching { activeClipMuxer?.finish() }
                activeClipMuxer = null
            }
            pendingEventMeta = null
            updateRoot()
        }
    }

    fun applyConfig(newConfig: CameraConfig) {
        val shouldRestart: Boolean
        synchronized(pipelineLock) {
            shouldRestart = active && (
                newConfig.resolution != config.resolution ||
                    newConfig.cameraLens != config.cameraLens ||
                    newConfig.preBufferSec != config.preBufferSec ||
                    newConfig.storageMode != config.storageMode
                )
            config = newConfig
            motionDetector.sensitivity = newConfig.motionSensitivity
            if (!shouldRestart) {
                updateDetectorMaskLocked()
                applyNightExposure()
                if (active) {
                    recordingFsm.updateEnvironment(active = true, armed = armed, thermalLevel = thermalLevel)
                }
            }
        }
        if (shouldRestart) {
            stop()
            start(newConfig, armed, thermalLevel)
        }
    }

    fun updateArm(armed: Boolean) {
        updateStateInternal(newArmed = armed, newThermal = null)
    }

    fun updateThermal(thermalLevel: ThermalLevel) {
        updateStateInternal(newArmed = null, newThermal = thermalLevel)
    }

    fun updateArmAndThermal(armed: Boolean, thermalLevel: ThermalLevel) {
        updateStateInternal(newArmed = armed, newThermal = thermalLevel)
    }

    private fun updateStateInternal(newArmed: Boolean?, newThermal: ThermalLevel?) {
        var unbindForThermal = false
        var rebindAfterThermal = false
        var unbindGen = 0L
        var encToRelease: LiveH264Encoder? = null
        val cfgToBind: CameraConfig
        synchronized(pipelineLock) {
            if (newArmed != null) this.armed = newArmed
            if (newThermal != null) this.thermalLevel = newThermal
            val curArmed = this.armed
            val curThermal = this.thermalLevel
            cfgToBind = config
            recordingFsm.updateEnvironment(active = active, armed = curArmed, thermalLevel = curThermal)
            if (active && curThermal == ThermalLevel.CRITICAL && cameraBoundForThermal) {
                unbindForThermal = true
                cameraBoundForThermal = false
                unbindGen = bindGeneration.incrementAndGet()
                encToRelease = liveEncoder
                liveEncoder = null
                preBufferRing.clear()
                lastSps = null
                lastPps = null
            } else if (active && !released && curThermal != ThermalLevel.CRITICAL && !cameraBoundForThermal) {
                rebindAfterThermal = true
                cameraBoundForThermal = true
            }
        }
        // Release encoder outside pipelineLock to prevent AB/BA lock inversion
        encToRelease?.let { runCatching { it.release() } }
        if (unbindForThermal) {
            onLog("WARN", "Alerta termico critico: pausando hardware CameraX temporariamente.")
            rtspServerProvider().let {
                it.disconnectClient()
                it.resetParameterSets()
            }
            ContextCompat.getMainExecutor(context).execute {
                if (bindGeneration.get() != unbindGen) return@execute
                clearCameraStateObserverOnMain()
                runCatching { cameraProvider?.unbindAll() }
                boundCamera = null
            }
        } else if (rebindAfterThermal) {
            onLog("INFO", "Temperatura normalizada: retomando CameraX.")
            startEncoderAndBindAsync(cfgToBind)
        }
    }

    fun updateLowLight(lowLight: Boolean) {
        lowLightActive = lowLight
        applyNightExposure()
    }

    fun start(initialConfig: CameraConfig, armed: Boolean, thermalLevel: ThermalLevel): Boolean {
        if (!hasCameraPermission()) {
            onLog("WARN", "Permissao CAMERA nao concedida; aguarde autorizacao na tela do celular.")
            return false
        }
        var needsBind = false
        synchronized(pipelineLock) {
            if (released) return false
            config = initialConfig
            this.armed = armed
            this.thermalLevel = thermalLevel
            motionDetector.sensitivity = initialConfig.motionSensitivity
            motionDetector.requestReset()
            preBufferRing = H264PreBufferRing(maxDurationUs = initialConfig.preBufferSec.coerceIn(0, 15) * 1_000_000L)

            if (active) {
                recordingFsm.updateEnvironment(active = true, armed = armed, thermalLevel = thermalLevel)
                if (thermalLevel != ThermalLevel.CRITICAL && !cameraBoundForThermal) {
                    cameraBoundForThermal = true
                    needsBind = true
                } else {
                    return true
                }
            } else {
                active = true
                if (thermalLevel == ThermalLevel.CRITICAL) {
                    cameraBoundForThermal = false
                    recordingFsm.updateEnvironment(active = true, armed = armed, thermalLevel = thermalLevel)
                    return true
                }
                cameraBoundForThermal = true
                needsBind = true
            }
        }
        return if (needsBind) startEncoderAndBindAsync(initialConfig) else true
    }

    private fun submitAnalysisTask(task: () -> Unit) {
        if (analysisExec.isShutdown) return
        runCatching { analysisExec.execute(task) }
    }

    private fun startEncoderAndBindAsync(cfg: CameraConfig): Boolean = synchronized(encoderStartLock) {
        val (encW, encH) = if (cfg.resolution == "1080p") 1920 to 1080 else 1280 to 720
        val enc = LiveH264Encoder(
            width = encW,
            height = encH,
            fps = 12,
            bitrate = if (cfg.resolution == "1080p") 2_200_000 else 1_400_000,
            onNal = { _, _, _ -> },
            onConfig = { sps, pps ->
                if (sps != null) lastSps = sps.copyOf()
                if (pps != null) lastPps = pps.copyOf()
                synchronized(pipelineLock) {
                    preBufferRing.updateConfig(sps, pps)
                    activeClipMuxer?.updateConfig(sps, pps)
                }
                rtspServerProvider().setParameterSets(sps, pps)
            },
            onAccessUnit = { nals, ptsUs, isKey ->
                var inlineSps: ByteArray? = null
                var inlinePps: ByteArray? = null
                for (nal in nals) {
                    if (nal.isNotEmpty()) {
                        val nalType = nal[0].toInt() and 0x1F
                        if (nalType == 7) {
                            inlineSps = nal.copyOf()
                            lastSps = inlineSps
                        } else if (nalType == 8) {
                            inlinePps = nal.copyOf()
                            lastPps = inlinePps
                        }
                    }
                }
                val annexB = LiveH264Encoder.buildAccessUnitAnnexB(nals)
                synchronized(pipelineLock) {
                    if (inlineSps != null || inlinePps != null) {
                        preBufferRing.updateConfig(inlineSps, inlinePps)
                        activeClipMuxer?.updateConfig(inlineSps, inlinePps)
                    }
                    if (annexB != null) {
                        val (auBytes, auIsKey) = annexB
                        preBufferRing.push(auBytes, ptsUs, auIsKey || isKey)
                        activeClipMuxer?.writeSample(auBytes, ptsUs, auIsKey || isKey)
                    }
                }
                rtspServerProvider().onAccessUnit(nals, ptsUs)
            }
        )
        runCatching { enc.start() }.onFailure { err ->
            val oldEnc: LiveH264Encoder?
            val failGen: Long
            synchronized(pipelineLock) {
                oldEnc = liveEncoder
                liveEncoder = null
                active = false
                cameraBoundForThermal = false
                failGen = bindGeneration.incrementAndGet()
            }
            oldEnc?.let { runCatching { it.release() } }
            runCatching { enc.release() }
            rtspServerProvider().let {
                it.disconnectClient()
                it.resetParameterSets()
            }
            ContextCompat.getMainExecutor(context).execute {
                if (bindGeneration.get() != failGen) return@execute
                clearCameraStateObserverOnMain()
                runCatching { cameraProvider?.unbindAll() }
                boundCamera = null
            }
            onLog("ERROR", "Falha ao iniciar encoder H.264: ${err.message}")
            return false
        }
        val gen: Long
        val oldEnc: LiveH264Encoder?
        val stillActive: Boolean
        val replacedExisting: Boolean
        synchronized(pipelineLock) {
            if (!active || released || thermalLevel == ThermalLevel.CRITICAL) {
                oldEnc = enc
                stillActive = active
                replacedExisting = false
                gen = -1L
            } else {
                oldEnc = liveEncoder
                replacedExisting = oldEnc != null
                if (replacedExisting) {
                    runCatching { activeClipMuxer?.finish() }
                    activeClipMuxer = null
                    pendingEventMeta = null
                    preBufferRing.clear()
                    lastSps = null
                    lastPps = null
                }
                liveEncoder = enc
                stillActive = true
                gen = bindGeneration.incrementAndGet()
            }
        }
        oldEnc?.let { runCatching { it.release() } }
        if (replacedExisting) {
            rtspServerProvider().let {
                it.disconnectClient()
                it.resetParameterSets()
            }
        }
        if (gen < 0L) return stillActive

        val targetLens = cfg.cameraLens
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (!active || !cameraBoundForThermal || bindGeneration.get() != gen) return@addListener
            runCatching {
                val provider = future.get()
                if (!active || !cameraBoundForThermal || bindGeneration.get() != gen) return@addListener
                cameraProvider = provider
                bindCameraUseCases(provider, encW, encH, targetLens, gen)
                submitAnalysisTask {
                    synchronized(pipelineLock) {
                        if (active && cameraBoundForThermal && bindGeneration.get() == gen) {
                            recordingFsm.updateEnvironment(
                                active = true,
                                armed = this.armed,
                                thermalLevel = this.thermalLevel
                            )
                        }
                    }
                }
                onLog("INFO", "Camera Sentinela iniciada (${encW}x${encH}).")
            }.onFailure { err ->
                onLog("ERROR", "Falha ao vincular CameraX: ${err.message}")
                submitAnalysisTask {
                    if (bindGeneration.get() == gen) {
                        stop()
                    }
                }
            }
        }, ContextCompat.getMainExecutor(context))
        return true
    }

    private fun clearCameraStateObserverOnMain() {
        val observer = cameraStateObserver ?: return
        observedCameraState?.removeObserver(observer)
        observedCameraState = null
        cameraStateObserver = null
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bindCameraUseCases(
        provider: ProcessCameraProvider,
        targetW: Int,
        targetH: Int,
        cameraLens: String,
        gen: Long
    ) {
        if (!active || !cameraBoundForThermal || bindGeneration.get() != gen) return
        clearCameraStateObserverOnMain()
        provider.unbindAll()
        val selector = if (cameraLens == "front") {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        val resSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(targetW, targetH),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .build()

        val analysisBuilder = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(resSelector)

        runCatching {
            Camera2Interop.Extender(analysisBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(10, 15))
        }

        val analysis = analysisBuilder.build()
        analysis.setAnalyzer(analysisExec) { image ->
            try {
                processFrame(image)
            } catch (err: Throwable) {
                onLog("WARN", "Erro no frame da camera: ${err.message}")
            } finally {
                image.close()
            }
        }

        val cam = provider.bindToLifecycle(lifecycleOwner, selector, analysis)
        boundCamera = cam
        val stateLiveData = cam.cameraInfo.cameraState
        val observer = Observer<CameraState> { st ->
            if (st.type == CameraState.Type.CLOSED &&
                st.error != null &&
                active &&
                cameraBoundForThermal &&
                bindGeneration.get() == gen
            ) {
                val now = System.currentTimeMillis()
                if (now - lastCameraRecoveryAtMs >= 10_000L) {
                    lastCameraRecoveryAtMs = now
                    onLog("WARN", "CameraX interrompida pelo SO (${st.error?.code}); tentando recuperar...")
                    submitAnalysisTask {
                        if (active && cameraBoundForThermal && bindGeneration.get() == gen) {
                            startEncoderAndBindAsync(config)
                        }
                    }
                }
            }
        }
        observedCameraState = stateLiveData
        cameraStateObserver = observer
        stateLiveData.observe(lifecycleOwner, observer)
        applyNightExposure()
    }

    fun stop() {
        stopInternal(shutdownAnalysisAfterUnbind = false)
    }

    private fun stopInternal(shutdownAnalysisAfterUnbind: Boolean) {
        val encToRelease: LiveH264Encoder?
        val unbindGen: Long
        synchronized(pipelineLock) {
            active = false
            cameraBoundForThermal = false
            unbindGen = bindGeneration.incrementAndGet()
            runCatching {
                recordingFsm.updateEnvironment(active = false, armed = armed, thermalLevel = thermalLevel)
            }
            runCatching { timelapseWriter?.close() }
            timelapseWriter = null
            runCatching { activeClipMuxer?.finish() }
            activeClipMuxer = null
            pendingEventMeta = null
            encToRelease = liveEncoder
            liveEncoder = null
            preBufferRing.clear()
            lastSnapshotJpeg = null
            lastSps = null
            lastPps = null
            reusableNv21 = null
        }
        encToRelease?.let { runCatching { it.release() } }
        rtspServerProvider().let {
            it.disconnectClient()
            it.resetParameterSets()
        }
        val posted = runCatching {
            ContextCompat.getMainExecutor(context).execute {
                if (bindGeneration.get() == unbindGen || shutdownAnalysisAfterUnbind) {
                    clearCameraStateObserverOnMain()
                    runCatching { cameraProvider?.unbindAll() }
                    boundCamera = null
                }
                if (shutdownAnalysisAfterUnbind) {
                    analysisExec.shutdown()
                }
            }
        }.isSuccess
        if (shutdownAnalysisAfterUnbind && !posted) {
            analysisExec.shutdown()
        }
        onLog("INFO", "Camera Sentinela parada.")
    }

    fun release() {
        released = true
        stopInternal(shutdownAnalysisAfterUnbind = true)
    }

    @SuppressLint("RestrictedApi")
    private fun processFrame(image: ImageProxy) {
        synchronized(pipelineLock) {
            if (!active || thermalLevel == ThermalLevel.CRITICAL) return
            val cfg = config
            val now = System.currentTimeMillis()
            lastRotationDegrees = image.imageInfo.rotationDegrees

            if (lastMaskRotation != lastRotationDegrees) {
                updateDetectorMaskLocked()
            }

            // Atualiza snapshot apenas na inicialização, sob demanda recente (< 8s) ou a cada 5s em alerta
            val snapInterval = if (now - lastSnapshotDemandAtMs < 8_000L) 1_200L else 5_000L
            if (lastSnapshotJpeg == null || now - lastSnapshotAtMs >= snapInterval) {
                val neededNv21 = image.width * image.height * 3 / 2
                if (reusableNv21 == null || reusableNv21?.size != neededNv21) {
                    reusableNv21 = ByteArray(neededNv21)
                }
                YuvFrameHelper.toJpegBytes(image, 76, reusableNv21, lastRotationDegrees)?.let {
                    lastSnapshotJpeg = it
                    lastSnapshotAtMs = now
                }
            }

            recordingFsm.tick()

            if (now - lastRetentionAtMs >= 60_000L) {
                lastRetentionAtMs = now
                enforceRetentionLocked(cfg)
            }

            // Feed H.264 para pre-buffer ou RTSP (inclusive durante DESCRIBE antes de PLAY!)
            val rtsp = rtspServerProvider()
            val needH264 = (armed && cfg.enabled) ||
                rtsp.streaming ||
                (rtsp.isRunning && (rtsp.clientConnected || lastSps == null || lastPps == null))
            val minH264Interval = if (thermalLevel == ThermalLevel.THROTTLE) 125L else 83L
            if (needH264 && now - lastH264FeedAtMs >= minH264Interval) {
                lastH264FeedAtMs = now
                liveEncoder?.feedImage(image, image.imageInfo.timestamp)
            }

            if (!armed) return

            YuvFrameHelper.fillLumaGrid(image, 64, 48, lumaGridBuffer)
            val motionRes = motionDetector.analyzeGrid(lumaGridBuffer)
            if (motionRes.triggered) {
                handleMotionTriggerLocked(image, cfg, now)
            } else if (recordingFsm.state == CameraRecordingState.TIMELAPSE) {
                val tlIntervalMs = cfg.timelapseIntervalSec.coerceIn(1, 300) * 1000L
                if (now - lastTimelapseAtMs >= tlIntervalMs && mediaRepo.hasRoomForNewRecording(cfg.storageCapBytes)) {
                    lastTimelapseAtMs = now
                    val writer = timelapseWriter ?: TimelapseMp4Writer(
                        outDir = mediaRepo.timelapseDir(),
                        width = 960,
                        height = 544,
                        playbackFps = 15,
                        rotationDegrees = lastRotationDegrees
                    ).also { timelapseWriter = it }
                    writer.encodeImage(image, "tl")
                }
            }
        }
    }

    private fun handleMotionTriggerLocked(image: ImageProxy, cfg: CameraConfig, now: Long) {
        var detectedLabels = emptyList<String>()
        var confidence = 0f
        var eventType = "MOTION"

        if (cfg.edgeAiEnabled && tflite.modelLoaded) {
            if (now - lastAiCheckAtMs < 500L) return
            lastAiCheckAtMs = now
            val reqW = tflite.requiredWidth()
            val reqH = tflite.requiredHeight()
            val argb = YuvFrameHelper.toArgbScaled(image, reqW, reqH, lastRotationDegrees)
            val detections = tflite.classifyRgb(argb, reqW, reqH, cfg.edgeAiMinConfidence)
            val allowed = detections.filter { it.label in cfg.edgeAiLabels }
            if (allowed.isEmpty()) {
                return
            }
            detectedLabels = allowed.map { it.label }.distinct()
            confidence = allowed.maxOf { it.score }
            eventType = detectedLabels.first().uppercase()
        }

        val wasIdle = recordingFsm.state != CameraRecordingState.RECORDING_EVENT
        if (wasIdle) {
            if (!mediaRepo.hasRoomForNewRecording(cfg.storageCapBytes)) {
                enforceRetentionLocked(cfg)
            }
            val jpeg = YuvFrameHelper.toJpegBytes(image, 82, reusableNv21, lastRotationDegrees)
            if (jpeg != null) {
                lastSnapshotJpeg = jpeg
                lastSnapshotAtMs = now
            }
            val hasDiskRoom = mediaRepo.hasRoomForNewRecording(cfg.storageCapBytes)
            val snapName = if (jpeg != null && hasDiskRoom) {
                val seq = eventSeq.incrementAndGet()
                val fn = "snap_${now}_${seq}.jpg"
                if (runCatching { mediaRepo.writeSnapshot(fn, jpeg) }.isSuccess) fn else null
            } else {
                null
            }
            val eventId = UUID.randomUUID().toString().take(8)
            val initialRecord = CameraEventRecord(
                id = eventId,
                timestampMs = now,
                type = eventType,
                confidence = confidence,
                detectedLabels = detectedLabels,
                clipFilename = null,
                snapshotFilename = snapName,
                durationSec = 0,
                sizeBytes = 0L,
                summary = if (detectedLabels.isNotEmpty()) {
                    "Detectado: ${detectedLabels.joinToString(", ")}"
                } else {
                    "Movimento detectado na cena"
                }
            )
            runCatching { mediaRepo.recordEvent(initialRecord) }
            pendingEventMeta = PendingEventMeta(
                id = eventId,
                timestampMs = now,
                type = eventType,
                labels = detectedLabels,
                confidence = confidence,
                snapshotFilename = snapName
            )
            onEventReady(initialRecord, jpeg)
        }

        recordingFsm.onTriggerDetected(eventType)
        if (wasIdle && activeClipMuxer == null) {
            pendingEventMeta = null
        }
    }

    private fun enforceRetentionLocked(cfg: CameraConfig) {
        val protected = HashSet<String>().apply {
            timelapseWriter?.activeTmpFilename()?.let { add(it) }
            activeClipMuxer?.tempFilename?.let { add(it) }
            activeClipMuxer?.targetFilename?.let { add(it) }
        }
        mediaRepo.enforceRetention(
            capBytes = cfg.storageCapBytes,
            timelapseRetentionDays = cfg.timelapseRetentionDays,
            eventRetentionDays = cfg.eventRetentionDays,
            protectedFilenames = protected
        )
    }

    private fun updateDetectorMaskLocked() {
        val parsed = MotionMask.parseOrEmpty(config.motionMaskSpec)
        val rot = lastRotationDegrees
        lastMaskRotation = rot
        motionDetector.setMask(MotionMask.toDetectorCells(parsed, rot))
    }

    private fun applyNightExposure() {
        val cam = boundCamera ?: return
        val range = cam.cameraInfo.exposureState.exposureCompensationRange
        val targetIndex = if (lowLightActive && config.nightExposureBoost && range.upper > 0) {
            (range.upper * 0.6f).roundToInt().coerceIn(0, range.upper)
        } else {
            0
        }
        ContextCompat.getMainExecutor(context).execute {
            runCatching { cam.cameraControl.setExposureCompensationIndex(targetIndex) }
        }
    }
}
