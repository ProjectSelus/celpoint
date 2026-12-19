package com.celpoint.app.camera

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.camera.core.ImageProxy
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Codifica frames discretos de timelapse em MP4 H.264 com rotação segura via `.tmp`,
 * suporte a `COLOR_FormatYUV420Flexible`/`KEY_STRIDE`/`KEY_SLICE_HEIGHT`, fallback HW -> SW
 * e drain de outputs entre tentativas de `END_OF_STREAM` (evita deadlock sob backpressure).
 */
class TimelapseMp4Writer(
    private val outDir: File,
    private val width: Int = 960,
    private val height: Int = 544,
    private val playbackFps: Int = 15,
    private val rotationDegrees: Int = 0
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var frameIndex = 0L
    private var openedAtMs = 0L
    private var semiPlanar = true
    private var flexibleYuv = false
    private var inputStride = width
    private var inputSliceHeight = height
    private var workBuffer: ByteArray? = null
    private var currentTmpFile: File? = null
    private var currentFinalFile: File? = null
    private val info = MediaCodec.BufferInfo()

    fun activeTmpFilename(): String? = currentTmpFile?.name

    @Synchronized
    fun encodeImage(image: ImageProxy, filenamePrefix: String) {
        val now = System.currentTimeMillis()
        if (codec == null || (now - openedAtMs) >= ROTATION_MS) {
            close()
            if (!openNewSegment(filenamePrefix, now)) return
        }
        val mc = codec ?: return
        val inIdx = runCatching { mc.dequeueInputBuffer(5_000) }.getOrDefault(-1)
        if (inIdx >= 0) {
            val ptsUs = frameIndex * 1_000_000L / playbackFps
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
                    frameIndex++
                    queued = true
                } else {
                    val bufBytes = workBuffer ?: ByteArray(inputStride * inputSliceHeight * 3 / 2).also { workBuffer = it }
                    val requiredBytes = YuvFrameHelper.fillYuv420WithStride(
                        image = image,
                        dstW = width,
                        dstH = height,
                        stride = inputStride,
                        sliceHeight = inputSliceHeight,
                        semiPlanar = semiPlanar,
                        out = bufBytes
                    )
                    val buf = mc.getInputBuffer(inIdx)
                    if (buf != null) {
                        buf.clear()
                        val count = minOf(requiredBytes, buf.remaining())
                        buf.put(bufBytes, 0, count)
                        mc.queueInputBuffer(inIdx, 0, count, ptsUs, 0)
                        frameIndex++
                        queued = true
                    }
                }
            }
            if (!queued) {
                runCatching { mc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0) }
            }
        }
        drain(endOfStream = false)
    }

    private fun openNewSegment(prefix: String, nowMs: Long): Boolean {
        outDir.mkdirs()
        val seq = SEGMENT_SEQ.incrementAndGet()
        val baseName = "${prefix}_${nowMs}_${seq}.mp4"
        val tmp = File(outDir, "$baseName.tmp")
        val finalF = File(outDir, baseName)

        val candidates = runCatching { LiveH264Encoder.selectAvcCodecCandidates(width, height) }.getOrNull()
            ?: return false
        for (selected in candidates) {
            var mc: MediaCodec? = null
            var mx: MediaMuxer? = null
            try {
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, selected.colorFormat)
                    setInteger(MediaFormat.KEY_BIT_RATE, 900_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, playbackFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }

                mc = MediaCodec.createByCodecName(selected.name)
                mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                mc.start()

                val actualFmt = runCatching { mc.inputFormat }.getOrNull()
                inputStride = actualFmt?.let {
                    if (it.containsKey(MediaFormat.KEY_STRIDE)) it.getInteger(MediaFormat.KEY_STRIDE) else width
                }?.coerceAtLeast(width) ?: width
                inputSliceHeight = actualFmt?.let {
                    if (it.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) it.getInteger(MediaFormat.KEY_SLICE_HEIGHT) else height
                }?.coerceAtLeast(height) ?: height

                semiPlanar = if (actualFmt?.containsKey(MediaFormat.KEY_COLOR_FORMAT) == true) {
                    actualFmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) != LiveH264Encoder.COLOR_FMT_YUV420_PLANAR
                } else {
                    selected.semiPlanar
                }
                flexibleYuv = selected.flexibleYuv

                mx = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val rot = ((rotationDegrees % 360) + 360) % 360
                if (rot != 0) runCatching { mx.setOrientationHint(rot) }

                codec = mc
                muxer = mx
                trackIndex = -1
                muxerStarted = false
                frameIndex = 0L
                openedAtMs = nowMs
                workBuffer = if (flexibleYuv) null else ByteArray(inputStride * inputSliceHeight * 3 / 2)
                currentTmpFile = tmp
                currentFinalFile = finalF
                return true
            } catch (_: Throwable) {
                runCatching { mc?.release() }
                runCatching { mx?.release() }
                runCatching { tmp.delete() }
            }
        }
        return false
    }

    private fun drain(endOfStream: Boolean) {
        val mc = codec ?: return
        val mx = muxer ?: return
        if (endOfStream) {
            // Drena saídas pendentes antes e entre tentativas de enfileirar EOS para evitar deadlock
            drainAvailableOutputs(mc, mx, timeoutUs = 0L, stopOnTryAgain = true)
            var eosQueued = false
            for (attempt in 0 until 10) {
                val inIdx = try {
                    mc.dequeueInputBuffer(5_000)
                } catch (_: Throwable) {
                    return
                }
                if (inIdx >= 0) {
                    val ptsUs = frameIndex * 1_000_000L / playbackFps
                    try {
                        mc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                    } catch (_: Throwable) {
                        return
                    }
                    break
                }
                drainAvailableOutputs(mc, mx, timeoutUs = 0L, stopOnTryAgain = true)
            }
            if (!eosQueued) {
                drainAvailableOutputs(mc, mx, timeoutUs = 0L, stopOnTryAgain = true)
                return
            }
            drainAvailableOutputs(mc, mx, timeoutUs = 5_000L, stopOnTryAgain = false)
        } else {
            drainAvailableOutputs(mc, mx, timeoutUs = 5_000L, stopOnTryAgain = true)
        }
    }

    private fun drainAvailableOutputs(
        mc: MediaCodec,
        mx: MediaMuxer,
        timeoutUs: Long,
        stopOnTryAgain: Boolean
    ): Boolean {
        var emptyTries = 0
        while (true) {
            val outIdx = try {
                mc.dequeueOutputBuffer(info, timeoutUs)
            } catch (_: Throwable) {
                return false
            }
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (stopOnTryAgain) return false
                    emptyTries++
                    if (emptyTries >= MAX_EOS_POLL_RETRIES) return false
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyTries = 0
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(mc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    emptyTries = 0
                }
                outIdx >= 0 -> {
                    emptyTries = 0
                    var eosSeen = false
                    try {
                        eosSeen = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val encoded = mc.getOutputBuffer(outIdx)
                        if (encoded != null && info.size > 0 && muxerStarted) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (!isConfig) {
                                encoded.limit(info.offset + info.size)
                                encoded.position(info.offset)
                                mx.writeSampleData(trackIndex, encoded, info)
                            } else if (isKey) {
                                encoded.limit(info.offset + info.size)
                                encoded.position(info.offset)
                                val packet = ByteArray(info.size)
                                encoded.get(packet)
                                val clean = LiveH264Encoder.buildAccessUnitAnnexB(LiveH264Encoder.splitAnnexB(packet))
                                if (clean != null) {
                                    val (bytes, hasIdr) = clean
                                    val sampleInfo = MediaCodec.BufferInfo().apply {
                                        set(
                                            0,
                                            bytes.size,
                                            info.presentationTimeUs,
                                            if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                        )
                                    }
                                    mx.writeSampleData(trackIndex, ByteBuffer.wrap(bytes), sampleInfo)
                                }
                            }
                        }
                    } finally {
                        runCatching { mc.releaseOutputBuffer(outIdx, false) }
                    }
                    if (eosSeen) return true
                }
                else -> return false
            }
        }
    }

    @Synchronized
    fun close() {
        val tmp = currentTmpFile
        val finalF = currentFinalFile
        val wroteFrames = frameIndex > 0
        if (codec != null) {
            if (wroteFrames) runCatching { drain(endOfStream = true) }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
        val muxerStopOk = if (muxer != null && muxerStarted) {
            runCatching { muxer?.stop() }.isSuccess
        } else {
            false
        }
        runCatching { muxer?.release() }
        codec = null
        muxer = null
        muxerStarted = false
        workBuffer = null
        currentTmpFile = null
        currentFinalFile = null

        if (tmp != null && finalF != null) {
            if (wroteFrames && muxerStopOk && tmp.exists() && tmp.length() > 512L) {
                val moved = runCatching {
                    Files.move(tmp.toPath(), finalF.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }.isSuccess
                if (!moved) runCatching { tmp.delete() }
            } else {
                runCatching { tmp.delete() }
            }
        }
    }

    companion object {
        private const val ROTATION_MS = 30L * 60L * 1000L
        private const val MAX_EOS_POLL_RETRIES = 60
        private val SEGMENT_SEQ = AtomicLong(0L)
    }
}
