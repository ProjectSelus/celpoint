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

            // Camada 2 (cota 5500 bytes < 6144 usados): prioriza purgar timelapse (recentTl) antes de clipe de evento (eventClip)
            val freedQuota = repo.enforceRetention(
                capBytes = 5500L,
                timelapseRetentionDays = 3,
                eventRetentionDays = 14,
                protectedFilenames = setOf("clip_open.mp4")
            )
            assertTrue(freedQuota >= 1024L)
            assertFalse(recentTl.exists())
            assertTrue(eventClip.exists())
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
            assertEquals(listOf("ev1"), repo.listEvents().map { it.id })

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
            assertEquals(listOf("ev1"), repo.listEvents().map { it.id })

            // Path traversal e .tmp bloqueados
            assertThrows(IllegalArgumentException::class.java) {
                repo.resolveMediaFile("clip", "../events.json")
            }
            assertThrows(IllegalArgumentException::class.java) {
                repo.resolveMediaFile("clip", "clip_1.mp4.tmp")
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun updatesEventWithClipMetadataAndPreservesAlertOnlyEventsUntilExpiry() {
        val tempRoot = Files.createTempDirectory("celpoint-cam-events").toFile()
        var now = 20L * 24L * 3600L * 1000L
        try {
            val repo = CameraMediaRepository(tempRoot, minFreeDiskReserveBytes = 0L) { now }

            val alertOnly = CameraEventRecord(
                id = "ev-alert",
                timestampMs = now - 10_000L,
                type = "PERSON",
                clipFilename = null,
                snapshotFilename = null,
                summary = "Detectado: person"
            )
            repo.recordEvent(alertOnly)

            // Evento sem arquivos de midia (ex.: disco cheio ou alerta T=0) permanece ate expirar por idade
            repo.enforceRetention(
                capBytes = 100_000L,
                timelapseRetentionDays = 3,
                eventRetentionDays = 14
            )
            assertEquals(1, repo.listEvents().size)
            assertEquals("ev-alert", repo.listEvents().first().id)

            // Atualiza metadados do clipe no mesmo registro, sem duplicar
            val updated = repo.updateEventClip(
                eventId = "ev-alert",
                clipFilename = "clip_1.mp4",
                durationSec = 18,
                sizeBytes = 2048L
            )
            assertEquals("clip_1.mp4", updated?.clipFilename)
            assertEquals(18, updated?.durationSec)
            assertEquals(2048L, updated?.sizeBytes)
            assertEquals(1, repo.listEvents().size)
            assertEquals("clip_1.mp4", repo.listEvents().first().clipFilename)
            assertEquals(18, repo.listEvents().first().durationSec)
            assertEquals(2048L, repo.listEvents().first().sizeBytes)

            // Novo evento alert-only expirado (> 14d) e removido pela retencao
            repo.recordEvent(
                CameraEventRecord(
                    id = "ev-old-alert",
                    timestampMs = now - 15L * 24L * 3600L * 1000L,
                    type = "MOTION",
                    clipFilename = null,
                    snapshotFilename = null
                )
            )
            File(repo.clipsDir(), "clip_1.mp4").writeBytes(ByteArray(2048))
            repo.enforceRetention(
                capBytes = 100_000L,
                timelapseRetentionDays = 3,
                eventRetentionDays = 14
            )
            assertEquals(1, repo.listEvents().size)
            assertEquals("ev-alert", repo.listEvents().first().id)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun deleteMediaPreservesSiblingReferenceUntilBothFilesAreRemoved() {
        val tempRoot = Files.createTempDirectory("celpoint-cam-sibling").toFile()
        try {
            val repo = CameraMediaRepository(tempRoot, minFreeDiskReserveBytes = 0L)
            File(repo.clipsDir(), "clip_both.mp4").writeBytes(ByteArray(1024))
            repo.writeSnapshot("snap_both.jpg", ByteArray(256))
            repo.recordEvent(
                CameraEventRecord(
                    id = "ev-both",
                    timestampMs = System.currentTimeMillis(),
                    type = "PERSON",
                    clipFilename = "clip_both.mp4",
                    snapshotFilename = "snap_both.jpg",
                    durationSec = 12,
                    sizeBytes = 1024L
                )
            )

            // Deleting clip keeps event with cleared clip fields and intact snapshot
            assertTrue(repo.deleteMedia("clip", "clip_both.mp4"))
            val afterClipDelete = repo.listEvents()
            assertEquals(1, afterClipDelete.size)
            assertEquals(null, afterClipDelete.first().clipFilename)
            assertEquals(0, afterClipDelete.first().durationSec)
            assertEquals(0L, afterClipDelete.first().sizeBytes)
            assertEquals("snap_both.jpg", afterClipDelete.first().snapshotFilename)

            // Deleting remaining snapshot removes event completely
            assertTrue(repo.deleteMedia("snapshot", "snap_both.jpg"))
            assertEquals(0, repo.listEvents().size)

            // Vice versa: deleting snapshot first preserves clip
            File(repo.clipsDir(), "clip_both2.mp4").writeBytes(ByteArray(512))
            repo.writeSnapshot("snap_both2.jpg", ByteArray(128))
            repo.recordEvent(
                CameraEventRecord(
                    id = "ev-both2",
                    timestampMs = System.currentTimeMillis(),
                    type = "PET",
                    clipFilename = "clip_both2.mp4",
                    snapshotFilename = "snap_both2.jpg",
                    durationSec = 6,
                    sizeBytes = 512L
                )
            )
            assertTrue(repo.deleteMedia("snapshot", "snap_both2.jpg"))
            val afterSnapDelete = repo.listEvents()
            assertEquals(1, afterSnapDelete.size)
            assertEquals("clip_both2.mp4", afterSnapDelete.first().clipFilename)
            assertEquals(null, afterSnapDelete.first().snapshotFilename)
            assertTrue(repo.deleteMedia("clip", "clip_both2.mp4"))
            assertEquals(0, repo.listEvents().size)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun hasRoomForNewRecordingRespectsReserveAndQuotaBoundaries() {
        val tempRoot = Files.createTempDirectory("celpoint-cam-reserve").toFile()
        var freeSpace = 0L
        try {
            val reserve = 1_000L
            val cap = 500L
            val repo = CameraMediaRepository(
                initialRoot = tempRoot,
                minFreeDiskReserveBytes = reserve,
                freeSpaceProvider = { freeSpace }
            )

            File(repo.clipsDir(), "clip_fill.mp4").writeBytes(ByteArray(500))

            // free == 0 -> false
            freeSpace = 0L
            assertFalse(repo.hasRoomForNewRecording(cap))

            // free < reserve -> false
            freeSpace = reserve - 1L
            assertFalse(repo.hasRoomForNewRecording(cap))

            // free == reserve and used == cap -> true (aligned with enforceRetention)
            freeSpace = reserve
            assertTrue(repo.hasRoomForNewRecording(cap))

            // free > reserve and used > cap -> false
            freeSpace = reserve + 500L
            assertFalse(repo.hasRoomForNewRecording(499L))

            // cap <= 0 -> false
            assertFalse(repo.hasRoomForNewRecording(0L))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun corruptedEventsJsonIsQuarantinedBeforeNewWrites() {
        val tempRoot = Files.createTempDirectory("celpoint-cam-corrupt").toFile()
        val now = 123_456_789L
        try {
            val repo = CameraMediaRepository(tempRoot, minFreeDiskReserveBytes = 0L) { now }
            val eventsFile = File(tempRoot, "events.json")
            eventsFile.writeText("{invalid json")

            assertEquals(emptyList<CameraEventRecord>(), repo.listEvents())
            val backup = File(tempRoot, "events.json.corrupt.$now")
            assertTrue(backup.exists())
            assertEquals("{invalid json", backup.readText())

            val fresh = CameraEventRecord(id = "ev-new", timestampMs = now, type = "MOTION")
            repo.recordEvent(fresh)
            assertEquals(listOf(fresh), repo.listEvents())
            assertTrue(backup.exists())
            assertEquals("{invalid json", backup.readText())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun updateStorageRootSwitchesAndIsolatesDirectories() {
        val rootA = Files.createTempDirectory("celpoint-cam-root-a").toFile()
        val rootB = Files.createTempDirectory("celpoint-cam-root-b").toFile()
        try {
            val repo = CameraMediaRepository(rootA, minFreeDiskReserveBytes = 0L)
            repo.recordEvent(CameraEventRecord(id = "ev-a", timestampMs = 1000L, type = "PERSON"))
            repo.writeSnapshot("snap_a.jpg", ByteArray(64))

            repo.updateStorageRoot(rootB)
            assertEquals(rootB.absolutePath, repo.activeRootPath())
            assertTrue(File(rootB, "clips").isDirectory)
            assertTrue(File(rootB, "timelapse").isDirectory)
            assertTrue(File(rootB, "snapshots").isDirectory)
            assertEquals(0, repo.listEvents().size)
            assertEquals(0, repo.listMedia().size)

            repo.recordEvent(CameraEventRecord(id = "ev-b", timestampMs = 2000L, type = "CAR"))
            assertEquals(listOf("ev-b"), repo.listEvents().map { it.id })

            repo.updateStorageRoot(rootA)
            assertEquals(listOf("ev-a"), repo.listEvents().map { it.id })
            assertEquals(1, repo.listMedia("snapshot").size)
        } finally {
            rootA.deleteRecursively()
            rootB.deleteRecursively()
        }
    }
}
