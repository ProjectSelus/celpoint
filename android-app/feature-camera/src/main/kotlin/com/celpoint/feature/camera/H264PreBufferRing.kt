package com.celpoint.feature.camera

/**
 * Anel em RAM de NAL units H.264 já comprimidas (não YUV bruto) para pré-buffer
 * de eventos sem consumo excessivo de memória nem desgaste constante da flash.
 */
class H264PreBufferRing(
    private val maxDurationUs: Long = 6_000_000L,
    private val maxBytes: Int = 8 * 1024 * 1024
) {
    data class NalSample(
        val data: ByteArray,
        val ptsUs: Long,
        val isKeyFrame: Boolean
    )

    data class Snapshot(
        val sps: ByteArray?,
        val pps: ByteArray?,
        val samples: List<NalSample>
    )

    private val queue = ArrayDeque<NalSample>()
    private var totalBytes = 0
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    @Synchronized
    fun updateConfig(spsNal: ByteArray?, ppsNal: ByteArray?) {
        if (spsNal != null) sps = spsNal.copyOf()
        if (ppsNal != null) pps = ppsNal.copyOf()
    }

    @Synchronized
    fun push(nal: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        if (nal.isEmpty() || maxDurationUs <= 0L || maxBytes <= 0) return
        val copy = nal.copyOf()
        if (copy.size > maxBytes) return
        queue.addLast(NalSample(copy, ptsUs, isKeyFrame))
        totalBytes += copy.size
        trimLocked(ptsUs)
    }

    private fun trimLocked(latestPtsUs: Long) {
        while (queue.size > 1 && totalBytes > maxBytes) {
            val removed = queue.removeFirst()
            totalBytes -= removed.data.size
        }
        while (queue.size > 1) {
            val first = queue.first()
            if (latestPtsUs - first.ptsUs <= maxDurationUs) break
            queue.removeFirst()
            totalBytes -= first.data.size
        }
    }

    /**
     * Retorna os parâmetros SPS/PPS + sequência de frames começando no keyframe (IDR)
     * mais antigo presente no anel, garantindo que o MP4 gravado seja decodificável.
     */
    @Synchronized
    fun snapshotFromKeyFrame(): Snapshot {
        val list = queue.toList()
        val idrIndex = list.indexOfFirst { it.isKeyFrame }
        if (idrIndex < 0) {
            return Snapshot(sps?.copyOf(), pps?.copyOf(), emptyList())
        }
        val slice = list.subList(idrIndex, list.size).map {
            NalSample(it.data.copyOf(), it.ptsUs, it.isKeyFrame)
        }
        return Snapshot(sps?.copyOf(), pps?.copyOf(), slice)
    }

    @Synchronized
    fun currentBytes(): Int = totalBytes

    @Synchronized
    fun sampleCount(): Int = queue.size

    @Synchronized
    fun clear() {
        queue.clear()
        totalBytes = 0
    }
}
