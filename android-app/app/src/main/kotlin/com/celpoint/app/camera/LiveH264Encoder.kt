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
    private val onConfig: (sps: ByteArray?, pps: ByteArray?) -> Unit,
    private val onAccessUnit: ((nals: List<ByteArray>, ptsUs: Long, isKeyFrame: Boolean) -> Unit)? = null
) {
    data class SelectedAvcCodec(
        val name: String,
        val colorFormat: Int,
        val semiPlanar: Boolean,
        val flexibleYuv: Boolean = false,
        val hardwareAccelerated: Boolean = false
    )

    data class CodecCandidate(
        val name: String,
        val isHardwareAccelerated: Boolean,
        val isSoftwareOnly: Boolean,
        val colorFormats: Set<Int>,
        val supportedSize: Boolean = true
    )

    private var codec: MediaCodec? = null
    private var semiPlanar = true
    private var flexibleYuv = false
    private var inputStride = width
    private var inputSliceHeight = height
    private var workBuffer: ByteArray? = null
    private val info = MediaCodec.BufferInfo()
    private var started = false
    private var startPtsUs = -1L
    private var lastInputPtsUs = -1L

    @Synchronized
    fun start() {
        if (started) return
        val candidates = selectAvcCodecCandidates(width, height)
        var lastError: Throwable? = null
        for (selected in candidates) {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, selected.colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val mc = try {
                MediaCodec.createByCodecName(selected.name)
            } catch (t: Throwable) {
                lastError = t
                continue
            }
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

                semiPlanar = if (actualFormat?.containsKey(MediaFormat.KEY_COLOR_FORMAT) == true) {
                    actualFormat.getInteger(MediaFormat.KEY_COLOR_FORMAT) != COLOR_FMT_YUV420_PLANAR
                } else {
                    selected.semiPlanar
                }
                flexibleYuv = selected.flexibleYuv
                codec = mc
                workBuffer = if (flexibleYuv) null else ByteArray(inputStride * inputSliceHeight * 3 / 2)
                startPtsUs = -1L
                lastInputPtsUs = -1L
                started = true
                return
            } catch (t: Throwable) {
                lastError = t
                runCatching { mc.release() }
            }
        }
        throw (lastError ?: IllegalStateException("Nenhum encoder H.264 conseguiu iniciar para ${width}x${height}."))
    }

    fun feedImage(image: ImageProxy, timestampNs: Long) {
        val pendingConfigs = ArrayList<Pair<ByteArray?, ByteArray?>>(1)
        val pendingAccessUnits = ArrayList<Triple<List<ByteArray>, Long, Boolean>>(2)
        synchronized(this) {
            val mc = codec ?: return
            val nowUs = timestampNs / 1_000L
            if (startPtsUs < 0L) startPtsUs = nowUs
            val rawPtsUs = (nowUs - startPtsUs).coerceAtLeast(0L)
            val ptsUs = if (lastInputPtsUs >= 0L && rawPtsUs <= lastInputPtsUs) {
                lastInputPtsUs + 1_000L
            } else {
                rawPtsUs
            }
            lastInputPtsUs = ptsUs

            val inIdx = runCatching { mc.dequeueInputBuffer(5_000) }.getOrDefault(-1)
            if (inIdx >= 0) {
                var queued = false
                runCatching {
                    // Consultar capacity() ANTES de getInputImage(inIdx) (invalidação mútua do MediaCodec)
                    val bufCap = if (flexibleYuv) runCatching { mc.getInputBuffer(inIdx)?.capacity() }.getOrNull() else null
                    val inputImage = if (flexibleYuv) runCatching { mc.getInputImage(inIdx) }.getOrNull() else null
                    if (inputImage != null) {
                        val unpadded = YuvFrameHelper.fillMediaImageYuv420(image, inputImage)
                        val yRowStride = inputImage.planes.firstOrNull()?.rowStride ?: inputStride
                        val effStride = maxOf(inputStride, yRowStride)
                        val padded = effStride * inputSliceHeight * 3 / 2
                        val queueSize = if (bufCap != null && bufCap > 0) {
                            minOf(maxOf(unpadded, padded), bufCap)
                        } else {
                            unpadded
                        }
                        mc.queueInputBuffer(inIdx, 0, queueSize, ptsUs, 0)
                        queued = true
                    } else {
                        val yuv = workBuffer ?: ByteArray(inputStride * inputSliceHeight * 3 / 2).also { workBuffer = it }
                        val requiredBytes = YuvFrameHelper.fillYuv420WithStride(
                            image = image,
                            dstW = width,
                            dstH = height,
                            stride = inputStride,
                            sliceHeight = inputSliceHeight,
                            semiPlanar = semiPlanar,
                            out = yuv
                        )
                        val inBuf = mc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val count = minOf(requiredBytes, inBuf.remaining())
                            inBuf.put(yuv, 0, count)
                            mc.queueInputBuffer(inIdx, 0, count, ptsUs, 0)
                            queued = true
                        }
                    }
                }
                if (!queued) {
                    runCatching { mc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0) }
                }
            }

            while (true) {
                val outIdx = runCatching { mc.dequeueOutputBuffer(info, 0) }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = runCatching { mc.outputFormat }.getOrNull()
                        if (outFmt != null) {
                            val sps = extractCsdNal(outFmt, "csd-0", 7)
                            val pps = extractCsdNal(outFmt, "csd-1", 8)
                            if (sps != null || pps != null) {
                                pendingConfigs.add(sps to pps)
                            }
                        }
                        continue
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> continue
                    outIdx < 0 -> break
                    else -> {
                        try {
                            val outBuf = mc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                outBuf.limit(info.offset + info.size)
                                outBuf.position(info.offset)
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
                                }
                                if (nals.isNotEmpty() &&
                                    (!isConfig || nals.any { (it.firstOrNull()?.toInt()?.and(0x1F) ?: 0) in 1..5 })
                                ) {
                                    val hasIdr = nals.any { (it.firstOrNull()?.toInt()?.and(0x1F) ?: 0) == 5 }
                                    pendingAccessUnits.add(Triple(nals, info.presentationTimeUs, hasIdr))
                                }
                            }
                        } finally {
                            runCatching { mc.releaseOutputBuffer(outIdx, false) }
                        }
                    }
                }
            }
        }
        // Invoke callbacks outside synchronized(this) to prevent lock inversion with pipelineLock
        for ((sps, pps) in pendingConfigs) {
            onConfig(sps, pps)
        }
        val auCallback = onAccessUnit
        for ((nals, ptsUs, isKey) in pendingAccessUnits) {
            if (auCallback != null) {
                auCallback(nals, ptsUs, isKey)
            } else {
                for (nal in nals) {
                    val t = nal.firstOrNull()?.toInt()?.and(0x1F) ?: 0
                    onNal(nal, ptsUs, t == 5)
                }
            }
        }
    }

    private fun extractCsdNal(format: MediaFormat, key: String, expectedType: Int): ByteArray? {
        if (!format.containsKey(key)) return null
        val buf = format.getByteBuffer(key)?.duplicate() ?: return null
        if (buf.remaining() <= 0) return null
        val bytes = ByteArray(buf.remaining())
        buf.get(bytes)
        return splitAnnexB(bytes).firstOrNull { (it.firstOrNull()?.toInt()?.and(0x1F) ?: -1) == expectedType }
    }

    @Synchronized
    fun release() {
        started = false
        startPtsUs = -1L
        lastInputPtsUs = -1L
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        workBuffer = null
    }

    companion object {
        const val COLOR_FMT_YUV420_FLEXIBLE = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        @Suppress("DEPRECATION")
        const val COLOR_FMT_YUV420_SEMI_PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        @Suppress("DEPRECATION")
        const val COLOR_FMT_YUV420_PLANAR = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar

        fun rankAvcCodecs(candidates: List<CodecCandidate>): List<SelectedAvcCodec> {
            if (candidates.isEmpty()) {
                error("Nenhum encoder H.264 disponivel no dispositivo.")
            }
            val sizeFiltered = candidates.filter { it.supportedSize }.ifEmpty { candidates }
            val hw = sizeFiltered.filter { it.isHardwareAccelerated && !it.isSoftwareOnly }
            val sw = sizeFiltered.filter { !(it.isHardwareAccelerated && !it.isSoftwareOnly) }
            val ranked = ArrayList<SelectedAvcCodec>(sizeFiltered.size * 2)
            val seen = HashSet<Pair<String, Int>>()

            fun addUnique(candidate: CodecCandidate, colorFormat: Int, semiPlanar: Boolean, flexibleYuv: Boolean) {
                if (seen.add(candidate.name to colorFormat)) {
                    ranked += SelectedAvcCodec(
                        name = candidate.name,
                        colorFormat = colorFormat,
                        semiPlanar = semiPlanar,
                        flexibleYuv = flexibleYuv,
                        hardwareAccelerated = candidate.isHardwareAccelerated && !candidate.isSoftwareOnly
                    )
                }
            }

            fun collectFrom(pool: List<CodecCandidate>) {
                pool.filter { COLOR_FMT_YUV420_FLEXIBLE in it.colorFormats }
                    .forEach { addUnique(it, COLOR_FMT_YUV420_FLEXIBLE, semiPlanar = true, flexibleYuv = true) }
                pool.filter { COLOR_FMT_YUV420_SEMI_PLANAR in it.colorFormats }
                    .forEach { addUnique(it, COLOR_FMT_YUV420_SEMI_PLANAR, semiPlanar = true, flexibleYuv = false) }
                pool.filter { COLOR_FMT_YUV420_PLANAR in it.colorFormats }
                    .forEach { addUnique(it, COLOR_FMT_YUV420_PLANAR, semiPlanar = false, flexibleYuv = false) }
            }

            collectFrom(hw)
            collectFrom(sw)
            if (ranked.isEmpty()) {
                val first = sizeFiltered.first()
                addUnique(first, COLOR_FMT_YUV420_FLEXIBLE, semiPlanar = true, flexibleYuv = true)
            }
            return ranked
        }

        fun chooseBestAvcCodec(candidates: List<CodecCandidate>): SelectedAvcCodec =
            rankAvcCodecs(candidates).first()

        fun selectAvcCodecCandidates(width: Int, height: Int): List<SelectedAvcCodec> {
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val candidates = ArrayList<CodecCandidate>()
            for (info in codecs) {
                if (!info.isEncoder || info.isAlias) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
                val caps = runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }.getOrNull() ?: continue
                val sizeOk = caps.videoCapabilities?.isSizeSupported(width, height) ?: true
                candidates += CodecCandidate(
                    name = info.name,
                    isHardwareAccelerated = info.isHardwareAccelerated,
                    isSoftwareOnly = info.isSoftwareOnly,
                    colorFormats = caps.colorFormats.toSet(),
                    supportedSize = sizeOk
                )
            }
            return rankAvcCodecs(candidates)
        }

        fun selectAvcCodec(width: Int = 1280, height: Int = 720): SelectedAvcCodec =
            selectAvcCodecCandidates(width, height).first()

        /**
         * Empacota uma Access Unit multi-NAL em um único buffer Annex-B (ex.: `[SEI, IDR1, IDR2]`),
         * ignorando `SPS (7)`, `PPS (8)` e `AUD (9)` e exigindo ao menos um NAL VCL (`1..5`).
         */
        fun buildAccessUnitAnnexB(nals: List<ByteArray>): Pair<ByteArray, Boolean>? {
            var hasVcl = false
            var hasIdr = false
            var totalSize = 0
            val filtered = ArrayList<ByteArray>(nals.size)
            for (nal in nals) {
                if (nal.isEmpty()) continue
                val t = nal[0].toInt() and 0x1F
                if (t == 7 || t == 8 || t == 9) continue
                if (t in 1..5) {
                    hasVcl = true
                    if (t == 5) hasIdr = true
                }
                filtered += nal
                totalSize += 4 + nal.size
            }
            if (!hasVcl) return null
            val out = ByteArray(totalSize)
            var pos = 0
            for (nal in filtered) {
                out[pos++] = 0
                out[pos++] = 0
                out[pos++] = 0
                out[pos++] = 1
                System.arraycopy(nal, 0, out, pos, nal.size)
                pos += nal.size
            }
            return out to hasIdr
        }

        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val n = data.size
            if (n == 0) return emptyList()
            val starts = ArrayList<Int>(4)
            val codeStarts = ArrayList<Int>(4)
            var i = 0
            while (i + 2 < n) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    val prevStart = starts.lastOrNull() ?: 0
                    var codeStart = i
                    while (codeStart > prevStart && data[codeStart - 1] == 0.toByte()) {
                        codeStart--
                    }
                    codeStarts.add(codeStart)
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
    fun writeSample(nalOrAccessUnit: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (nalOrAccessUnit.isEmpty()) return
        val hasAnnexBStartCode =
            (nalOrAccessUnit.size >= 4 &&
                nalOrAccessUnit[0] == 0.toByte() &&
                nalOrAccessUnit[1] == 0.toByte() &&
                nalOrAccessUnit[2] == 0.toByte() &&
                nalOrAccessUnit[3] == 1.toByte()) ||
            (nalOrAccessUnit.size >= 3 &&
                nalOrAccessUnit[0] == 0.toByte() &&
                nalOrAccessUnit[1] == 0.toByte() &&
                nalOrAccessUnit[2] == 1.toByte())

        val payloadBytes: ByteArray
        val isIdr: Boolean
        if (hasAnnexBStartCode) {
            val parts = LiveH264Encoder.splitAnnexB(nalOrAccessUnit)
            var foundVcl = false
            var foundIdr = false
            var needsStrip = false
            for (part in parts) {
                if (part.isEmpty()) continue
                val t = part[0].toInt() and 0x1F
                when (t) {
                    7 -> {
                        needsStrip = true
                        sps = part.copyOf()
                        if (!started && pps != null) runCatching { startMuxerIfReady() }
                    }
                    8 -> {
                        needsStrip = true
                        pps = part.copyOf()
                        if (!started && sps != null) runCatching { startMuxerIfReady() }
                    }
                    9 -> needsStrip = true
                    in 1..5 -> {
                        foundVcl = true
                        if (t == 5) foundIdr = true
                    }
                }
            }
            if (!started || !foundVcl) return
            payloadBytes = if (needsStrip) {
                LiveH264Encoder.buildAccessUnitAnnexB(parts)?.first ?: return
            } else {
                nalOrAccessUnit
            }
            isIdr = foundIdr
        } else {
            val nalType = nalOrAccessUnit[0].toInt() and 0x1F
            if (nalType == 7) {
                sps = nalOrAccessUnit.copyOf()
                if (!started && pps != null) runCatching { startMuxerIfReady() }
                return
            }
            if (nalType == 8) {
                pps = nalOrAccessUnit.copyOf()
                if (!started && sps != null) runCatching { startMuxerIfReady() }
                return
            }
            // Ignora AUD (9) e SEI (6) avulsos fora de Access Unit VCL
            if (nalType == 6 || nalType == 9) return
            if (!started) return
            payloadBytes = nalOrAccessUnit
            isIdr = (nalType == 5)
        }

        if (waitingForFirstIdr) {
            if (!isIdr) return
            waitingForFirstIdr = false
        }

        if (basePtsUs < 0L) basePtsUs = ptsUs
        var relPtsUs = (ptsUs - basePtsUs).coerceAtLeast(0L)
        if (relPtsUs <= lastPtsUs) {
            relPtsUs = lastPtsUs + 1_000L
        }
        lastPtsUs = relPtsUs

        val needed = if (hasAnnexBStartCode) payloadBytes.size else 4 + payloadBytes.size
        if (directSampleBuf.capacity() < needed) {
            directSampleBuf = ByteBuffer.allocateDirect(needed)
        }
        directSampleBuf.clear()
        if (!hasAnnexBStartCode) {
            directSampleBuf.put(0); directSampleBuf.put(0); directSampleBuf.put(0); directSampleBuf.put(1)
        }
        directSampleBuf.put(payloadBytes)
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
