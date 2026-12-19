package com.celpoint.app.camera

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.camera.core.ImageProxy
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

/**
 * Codifica frames discretos de timelapse em MP4 H.264 com rotação segura via `.tmp`,
 * suporte a `KEY_STRIDE`/`KEY_SLICE_HEIGHT` e limite anti-hang no flush `END_OF_STREAM`.
 */
class TimelapseMp4Writer(
    private val outDir: File,
    private val width: Int = 960,
    private val height: Int = 540,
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
        val bufBytes = workBuffer ?: return
        val requiredBytes = YuvFrameHelper.fillYuv420WithStride(
            image = image,
            dstW = width,
            dstH = height,
            stride = inputStride,
            sliceHeight = inputSliceHeight,
            semiPlanar = semiPlanar,
            out = bufBytes
        )

        val inIdx = runCatching { mc.dequeueInputBuffer(5_000) }.getOrDefault(-1)
        if (inIdx >= 0) {
            val buf = mc.getInputBuffer(inIdx)
            if (buf != null) {
                buf.clear()
                val count = minOf(requiredBytes, buf.remaining())
                buf.put(bufBytes, 0, count)
                val ptsUs = frameIndex * 1_000_000L / playbackFps
                mc.queueInputBuffer(inIdx, 0, count, ptsUs, 0)
                frameIndex++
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

        var mc: MediaCodec? = null
        var mx: MediaMuxer? = null
        return try {
            val selected = LiveH264Encoder.selectAvcCodec()
            semiPlanar = selected.semiPlanar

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

            mx = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val rot = ((rotationDegrees % 360) + 360) % 360
            if (rot != 0) runCatching { mx.setOrientationHint(rot) }

            codec = mc
            muxer = mx
            trackIndex = -1
            muxerStarted = false
            frameIndex = 0L
            openedAtMs = nowMs
            workBuffer = ByteArray(inputStride * inputSliceHeight * 3 / 2)
            currentTmpFile = tmp
            currentFinalFile = finalF
            true
        } catch (_: Throwable) {
            runCatching { mc?.release() }
            runCatching { mx?.release() }
            runCatching { tmp.delete() }
            false
        }
    }

    private fun drain(endOfStream: Boolean) {
        val mc = codec ?: return
        val mx = muxer ?: return
        var eosQueued = false
        if (endOfStream) {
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
            }
            if (!eosQueued) return
        }

        var emptyTries = 0
        while (true) {
            val outIdx = try {
                mc.dequeueOutputBuffer(info, 5_000)
            } catch (_: Throwable) {
                return
            }
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    emptyTries++
                    if (emptyTries >= MAX_EOS_POLL_RETRIES) return
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyTries = 0
                    if (!muxerStarted) {
                        trackIndex = mx.addTrack(mc.outputFormat)
                        mx.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    emptyTries = 0
                    val encoded = mc.getOutputBuffer(outIdx)
                    if (encoded != null) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxerStarted) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            mx.writeSampleData(trackIndex, encoded, info)
                        }
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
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
