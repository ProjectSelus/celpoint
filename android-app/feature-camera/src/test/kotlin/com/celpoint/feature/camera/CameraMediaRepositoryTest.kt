package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraEventRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CameraMediaRepositoryTest {
    @Test
    fun enforcesTwoLayerRetentionDiskCapAndPathValidation() {
        val tempRoot = Files.createTempDirectory("celpoint-cam-repo").toFile()
        var now = 20L * 24L * 3600L * 1000L
        try {
            val repo = CameraMediaRepository(tempRoot, minFreeDiskReserveBytes = 0L) { now }

            val oldTl = File(repo.timelapseDir(), "tl_old.mp4").apply {
                writeBytes(ByteArray(1024))
                setLastModified(now - 5L * 24L * 3600L * 1000L) // 5 dias atras
            }
            val recentTl = File(repo.timelapseDir(), "tl_recent.mp4").apply {
                writeBytes(ByteArray(1024))
                setLastModified(now - 1L * 24L * 3600L * 1000L) // 1 dia atras
            }
            val eventClip = File(repo.clipsDir(), "clip_5d.mp4").apply {
                writeBytes(ByteArray(1024))
                setLastModified(now - 5L * 24L * 3600L * 1000L) // 5 dias atras (< 14d)
            }
            val activeClip = File(repo.clipsDir(), "clip_open.mp4").apply {
                writeBytes(ByteArray(4096))
                setLastModified(now - 10L * 24L * 3600L * 1000L)
            }

            repo.recordEvent(
                CameraEventRecord(
                    id = "ev1",
                    timestampMs = now - 5L * 24L * 3600L * 1000L,
                    type = "PERSON",
                    clipFilename = "clip_5d.mp4"
                )
            )

            // Retencao camada 1 (idade): timelapse 3d, eventos 14d, cap folgado 7000 bytes
            val freed = repo.enforceRetention(
                capBytes = 7000L,
                timelapseRetentionDays = 3,
                eventRetentionDays = 14,
                protectedFilenames = setOf("clip_open.mp4")
            )
            assertTrue(freed >= 1024L)
            assertFalse(oldTl.exists()) // expirado > 3d
            assertTrue(recentTl.exists())
            assertTrue(eventClip.exists()) // evento ainda dentro de 14d
            assertTrue(activeClip.exists()) // protegido

            // Camada 2 (cota 5500 bytes < 6144 usados): remove mais antigo nao protegido (eventClip)
            val freedQuota = repo.enforceRetention(
                capBytes = 5500L,
                timelapseRetentionDays = 3,
                eventRetentionDays = 14,
                protectedFilenames = setOf("clip_open.mp4")
            )
            assertTrue(freedQuota >= 1024L)
            assertFalse(eventClip.exists())
            assertTrue(recentTl.exists())
            assertTrue(activeClip.exists())

            // Tamper snapshot-only: deleteMedia remove evento e pruneOrphan remove quando arquivo some do disco
            val tamperSnap = repo.writeSnapshot("snap_tamper.jpg", ByteArray(256))
            tamperSnap.setLastModified(now - 60_000L)
            repo.recordEvent(
                CameraEventRecord(
                    id = "ev_tamper",
                    timestampMs = now - 60_000L,
                    type = "TAMPER",
                    snapshotFilename = "snap_tamper.jpg"
                )
            )
            assertTrue(repo.deleteMedia("snapshot", "snap_tamper.jpg"))
            assertEquals(0, repo.listEvents().size)

            val orphanSnap = repo.writeSnapshot("snap_orphan.jpg", ByteArray(256))
            orphanSnap.setLastModified(now - 60_000L)
            repo.recordEvent(
                CameraEventRecord(
                    id = "ev_orphan",
                    timestampMs = now - 60_000L,
                    type = "TAMPER",
                    snapshotFilename = "snap_orphan.jpg"
                )
            )
            assertTrue(orphanSnap.delete())

            val staleTmp = File(repo.timelapseDir(), "stale.mp4.tmp").apply {
                writeBytes(ByteArray(512))
                setLastModified(now - 2L * 3600L * 1000L)
            }
            repo.enforceRetention(capBytes = 100_000L, timelapseRetentionDays = 30, eventRetentionDays = 30)
            assertFalse(staleTmp.exists())
            assertEquals(0, repo.listEvents().size)

            // Path traversal bloqueado
            assertThrows(IllegalArgumentException::class.java) {
                repo.resolveMediaFile("clip", "../events.json")
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
