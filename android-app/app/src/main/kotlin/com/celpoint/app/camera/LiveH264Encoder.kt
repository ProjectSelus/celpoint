package com.celpoint.app.camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.camera.core.ImageProxy
import com.celpoint.feature.camera.H264PreBufferRing
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Encoder H.264 contínuo leve selecionando explicitamente o mesmo codec via `createByCodecName`,
 * respeitando `KEY_STRIDE` / `KEY_SLICE_HEIGHT` e emitindo `isKeyFrame = true` apenas para IDR (type 5).
 */
class LiveH264Encoder(
    val width: Int,
    val height: Int,
    private val fps: Int = 12,
    private val bitrate: Int = 1_400_000,
    private val onNal: (nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean) -> Unit,
    private val onConfig: (sps: ByteArray?, pps: ByteArray?) -> Unit
) {
    data class SelectedAvcCodec(val name: String, val colorFormat: Int, val semiPlanar: Boolean)

    private var codec: MediaCodec? = null
    private var semiPlanar = true
    private var inputStride = width
    private var inputSliceHeight = height
    private var workBuffer: ByteArray? = null
    private val info = MediaCodec.BufferInfo()
    private var started = false
    private var startPtsUs = -1L

    @Synchronized
    fun start() {
        if (started) return
        val selected = selectAvcCodec()
        semiPlanar = selected.semiPlanar

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, selected.colorFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val mc = MediaCodec.createByCodecName(selected.name)
        try {
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mc.start()
            val actualFormat = runCatching { mc.inputFormat }.getOrNull()
            inputStride = actualFormat?.let {
                if (it.containsKey(MediaFormat.KEY_STRIDE)) it.getInteger(MediaFormat.KEY_STRIDE) else width
            }?.coerceAtLeast(width) ?: width
            inputSliceHeight = actualFormat?.let {
                if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) it.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else height
            }?.coerceAtLeast(height) ?: height

            codec = mc
            workBuffer = ByteArray(inputStride * inputSliceHeight * 3 / 2)
            started = true
        } catch (t: Throwable) {
            runCatching { mc.release() }
            throw t
        }
    }

    fun feedImage(image: ImageProxy, timestampNs: Long) {
        val pendingConfigs = ArrayList<Pair<ByteArray?, ByteArray?>>(1)
        val pendingNals = ArrayList<Triple<ByteArray, Long, Boolean>>(4)
        synchronized(this) {
            val mc = codec ?: return
            val yuv = workBuffer ?: return
            val requiredBytes = YuvFrameHelper.fillYuv420WithStride(
                image = image,
                dstW = width,
                dstH = height,
                stride = inputStride,
                sliceHeight = inputSliceHeight,
                semiPlanar = semiPlanar,
                out = yuv
            )

            val nowUs = timestampNs / 1_000L
            if (startPtsUs < 0L) startPtsUs = nowUs
            val ptsUs = (nowUs - startPtsUs).coerceAtLeast(0L)

            val inIdx = runCatching { mc.dequeueInputBuffer(5_000) }.getOrDefault(-1)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val count = minOf(requiredBytes, inBuf.remaining())
                    inBuf.put(yuv, 0, count)
                    mc.queueInputBuffer(inIdx, 0, count, ptsUs, 0)
                }
            }

            while (true) {
                val outIdx = runCatching { mc.dequeueOutputBuffer(info, 0) }.getOrDefault(-1)
                if (outIdx < 0) break
                val outBuf = mc.getOutputBuffer(outIdx)
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset)
                    outBuf.limit(info.offset + info.size)
                    val packet = ByteArray(info.size)
                    outBuf.get(packet)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val nals = splitAnnexB(packet)
                    if (isConfig) {
                        var sps: ByteArray? = null
                        var pps: ByteArray? = null
                        for (nal in nals) {
                            val t = nal.firstOrNull()?.toInt()?.and(0x1F)
                            if (t == 7) sps = nal else if (t == 8) pps = nal
                        }
                        pendingConfigs.add(sps to pps)
                    } else {
                        for (nal in nals) {
                            val t = nal.firstOrNull()?.toInt()?.and(0x1F) ?: 0
                            pendingNals.add(Triple(nal, info.presentationTimeUs, t == 5))
                        }
                    }
                }
                mc.releaseOutputBuffer(outIdx, false)
            }
        }
        // Invoke callbacks outside synchronized(this) to prevent lock inversion with pipelineLock
        for ((sps, pps) in pendingConfigs) {
            onConfig(sps, pps)
        }
        for ((nal, ptsUs, isKey) in pendingNals) {
            onNal(nal, ptsUs, isKey)
        }
    }

    @Synchronized
    fun release() {
        started = false
        startPtsUs = -1L
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        workBuffer = null
    }

    companion object {
        fun selectAvcCodec(): SelectedAvcCodec {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            var planarFallback: SelectedAvcCodec? = null
            for (info in codecs) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
                val caps = runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }.getOrNull() ?: continue
                if (caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
                    return SelectedAvcCodec(
                        name = info.name,
                        colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                        semiPlanar = true
                    )
                }
                if (planarFallback == null &&
                    caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
                ) {
                    planarFallback = SelectedAvcCodec(
                        name = info.name,
                        colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                        semiPlanar = false
                    )
                }
            }
            if (planarFallback != null) return planarFallback
            val fallbackName = codecs.firstOrNull {
                it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
            }?.name ?: error("Nenhum encoder H.264 disponivel no dispositivo.")
            return SelectedAvcCodec(
                name = fallbackName,
                colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                semiPlanar = true
            )
        }

        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val n = data.size
            val starts = ArrayList<Int>(4)
            val codeStarts = ArrayList<Int>(4)
            var i = 0
            while (i + 2 < n) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    val fourByte = i > 0 && data[i - 1] == 0.toByte()
                    codeStarts.add(if (fourByte) i - 1 else i)
                    starts.add(i + 3)
                    i += 3
                } else {
                    i++
                }
            }
            if (starts.isEmpty()) return listOf(data)
            val out = ArrayList<ByteArray>(starts.size)
            for (k in starts.indices) {
                val s = starts[k]
                val end = if (k + 1 < codeStarts.size) codeStarts[k + 1] else n
                if (end > s) out.add(data.copyOfRange(s, end))
            }
            return out
        }
    }
}

/**
 * Grava um clipe MP4 a partir do anel de pré-buffer H.264 + frames ao vivo, reutilizando
 * buffer direto único e validando `muxer.stop()` antes de promover o arquivo `.tmp`.
 */
class ClipMuxerSession(
    private val finalFile: File,
    private val width: Int,
    private val height: Int,
    private val rotationDegrees: Int,
    preBuffer: H264PreBufferRing.Snapshot
) {
    private val tmpFile = File(finalFile.parentFile, "${finalFile.name}.tmp")
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var started = false
    private var basePtsUs = -1L
    private var lastPtsUs = -1L
    private var waitingForFirstIdr = true
    private var sps: ByteArray? = preBuffer.sps
    private var pps: ByteArray? = preBuffer.pps
    private val bufferInfo = MediaCodec.BufferInfo()
    private var directSampleBuf: ByteBuffer = ByteBuffer.allocateDirect(64 * 1024)

    val tempFilename: String = tmpFile.name
    val targetFilename: String = finalFile.name

    init {
        if (sps != null && pps != null) {
            runCatching { startMuxerIfReady() }
        }
        for (sample in preBuffer.samples) {
            writeSample(sample.data, sample.ptsUs, sample.isKeyFrame)
        }
    }

    @Synchronized
    fun updateConfig(spsNal: ByteArray?, ppsNal: ByteArray?) {
        if (spsNal != null) sps = spsNal.copyOf()
        if (ppsNal != null) pps = ppsNal.copyOf()
        if (!started && sps != null && pps != null) {
            runCatching { startMuxerIfReady() }
        }
    }

    @Synchronized
    fun writeSample(nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (nal.isEmpty()) return
        val nalType = nal[0].toInt() and 0x1F
        if (nalType == 7) {
            sps = nal.copyOf()
            if (!started && pps != null) runCatching { startMuxerIfReady() }
            return
        }
        if (nalType == 8) {
            pps = nal.copyOf()
            if (!started && sps != null) runCatching { startMuxerIfReady() }
            return
        }
        if (!started) return

        val isIdr = (nalType == 5)
        if (waitingForFirstIdr) {
            if (!isIdr && !isKeyFrame) return
            if (!isIdr) return
            waitingForFirstIdr = false
        }

        if (basePtsUs < 0L) basePtsUs = ptsUs
        var relPtsUs = (ptsUs - basePtsUs).coerceAtLeast(0L)
        if (relPtsUs <= lastPtsUs) {
            relPtsUs = lastPtsUs + 1_000L
        }
        lastPtsUs = relPtsUs

        val needed = 4 + nal.size
        if (directSampleBuf.capacity() < needed) {
            directSampleBuf = ByteBuffer.allocateDirect(needed)
        }
        directSampleBuf.clear()
        directSampleBuf.put(0); directSampleBuf.put(0); directSampleBuf.put(0); directSampleBuf.put(1)
        directSampleBuf.put(nal)
        directSampleBuf.flip()

        bufferInfo.set(0, needed, relPtsUs, if (isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        runCatching {
            muxer?.writeSampleData(trackIndex, directSampleBuf, bufferInfo)
        }
    }

    @Synchronized
    fun finish(): Pair<File?, Int> {
        val stopOk = if (started) {
            runCatching { muxer?.stop() }.isSuccess
        } else {
            false
        }
        runCatching { muxer?.release() }
        muxer = null
        val durSec = ((lastPtsUs.coerceAtLeast(1_000_000L)) / 1_000_000L).toInt().coerceAtLeast(1)

        if (stopOk && !waitingForFirstIdr && tmpFile.exists() && tmpFile.length() > 512L) {
            val moved = runCatching {
                Files.move(tmpFile.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            if (moved) return finalFile to durSec
        }
        runCatching { tmpFile.delete() }
        return null to 0
    }

    private fun startMuxerIfReady() {
        val s = sps ?: return
        val p = pps ?: return
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setByteBuffer("csd-0", withStartCode(s))
            setByteBuffer("csd-1", withStartCode(p))
        }
        val m = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val rot = ((rotationDegrees % 360) + 360) % 360
            if (rot != 0) runCatching { m.setOrientationHint(rot) }
            trackIndex = m.addTrack(format)
            m.start()
            muxer = m
            started = true
        } catch (t: Throwable) {
            runCatching { m.release() }
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun withStartCode(nal: ByteArray): ByteBuffer =
        ByteBuffer.allocate(4 + nal.size).apply {
            put(0); put(0); put(0); put(1)
            put(nal)
            flip()
        }
}
