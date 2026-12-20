package com.celpoint.feature.camera

import com.celpoint.core.common.model.CameraEventRecord
import com.celpoint.core.common.model.CameraMediaItem
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Repositório de mídia e eventos da Câmera Sentinela:
 * - Gerencia subpastas `clips/`, `timelapse/` e `snapshots/` + catálogo atômico `events.json`
 * - Aplica retenção em 2 camadas (timelapse curto vs eventos longos), teto de cota e reserva mínima livre
 * - Valida estritamente nomes de arquivos para impedir path traversal
 */
class CameraMediaRepository(
    initialRoot: File,
    private val minFreeDiskReserveBytes: Long = 512L * 1024L * 1024L,
    private val freeSpaceProvider: (File) -> Long = { it.usableSpace },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    @Volatile
    private var rootDir: File = initialRoot

    private var unquarantinedCorruptEvents: Boolean = false

    init {
        ensureDirs(rootDir)
    }

    @Synchronized
    fun updateStorageRoot(newRoot: File) {
        if (newRoot.absolutePath == rootDir.absolutePath) return
        ensureDirs(newRoot)
        rootDir = newRoot
        unquarantinedCorruptEvents = false
    }

    fun activeRootPath(): String = rootDir.absolutePath

    fun clipsDir(): File = File(rootDir, "clips").also { it.mkdirs() }
    fun timelapseDir(): File = File(rootDir, "timelapse").also { it.mkdirs() }
    fun snapshotsDir(): File = File(rootDir, "snapshots").also { it.mkdirs() }

    private fun eventsFile(): File = File(rootDir, "events.json")

    fun dirForKind(kind: String): File = when (kind.lowercase()) {
        "clip", "clips" -> clipsDir()
        "timelapse" -> timelapseDir()
        "snapshot", "snapshots" -> snapshotsDir()
        else -> throw IllegalArgumentException("Tipo de midia invalido: $kind")
    }

    fun normalizeKind(kind: String): String = when (kind.lowercase()) {
        "clip", "clips" -> "clip"
        "timelapse" -> "timelapse"
        "snapshot", "snapshots" -> "snapshot"
        else -> throw IllegalArgumentException("Tipo de midia invalido: $kind")
    }

    fun validateFilename(filename: String): String {
        val clean = filename.trim()
        require(clean.matches(FILENAME_REGEX)) {
            "Nome de arquivo invalido."
        }
        require(!clean.endsWith(".tmp", ignoreCase = true)) {
            "Arquivo temporario nao acessivel."
        }
        return clean
    }

    fun resolveMediaFile(kind: String, filename: String): File {
        val dir = dirForKind(kind)
        val cleanName = validateFilename(filename)
        val candidate = File(dir, cleanName).canonicalFile
        val canonicalDir = dir.canonicalFile
        require(candidate.parentFile == canonicalDir) { "Caminho fora do diretorio permitido." }
        return candidate
    }

    @Synchronized
    fun writeSnapshot(filename: String, jpegBytes: ByteArray): File {
        val dest = resolveMediaFile("snapshot", filename)
        val tmp = File(dest.parentFile, "$filename.tmp")
        tmp.writeBytes(jpegBytes)
        Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return dest
    }

    @Synchronized
    fun recordEvent(event: CameraEventRecord) {
        val existing = loadEventsLocked().toMutableList()
        existing.add(0, event)
        if (existing.size > MAX_EVENTS) {
            existing.subList(MAX_EVENTS, existing.size).clear()
        }
        saveEventsLocked(existing)
    }

    @Synchronized
    fun updateEventClip(
        eventId: String,
        clipFilename: String,
        durationSec: Int,
        sizeBytes: Long
    ): CameraEventRecord? {
        val existing = loadEventsLocked().toMutableList()
        val idx = existing.indexOfFirst { it.id == eventId }
        if (idx < 0) return null
        val updated = existing[idx].copy(
            clipFilename = clipFilename,
            durationSec = durationSec,
            sizeBytes = sizeBytes
        )
        existing[idx] = updated
        saveEventsLocked(existing)
        return updated
    }

    @Synchronized
    fun listEvents(limit: Int = 100): List<CameraEventRecord> =
        loadEventsLocked().take(limit.coerceIn(1, MAX_EVENTS))

    @Synchronized
    fun latestEvent(): CameraEventRecord? = loadEventsLocked().firstOrNull()

    @Synchronized
    fun listMedia(kind: String? = null): List<CameraMediaItem> {
        val kinds = if (kind.isNullOrBlank()) {
            listOf("clip", "timelapse", "snapshot")
        } else {
            listOf(normalizeKind(kind))
        }
        return kinds.flatMap { k ->
            val dir = dirForKind(k)
            val mime = if (k == "snapshot") "image/jpeg" else "video/mp4"
            (dir.listFiles()?.toList().orEmpty())
                .asSequence()
                .filter { it.isFile && !it.name.endsWith(".tmp") }
                .map {
                    CameraMediaItem(
                        filename = it.name,
                        kind = k,
                        sizeBytes = it.length(),
                        lastModifiedMs = it.lastModified(),
                        mimeType = mime
                    )
                }
                .toList()
        }.sortedByDescending { it.lastModifiedMs }
    }

    @Synchronized
    fun deleteMedia(kind: String, filename: String): Boolean {
        val file = resolveMediaFile(kind, filename)
        val normKind = normalizeKind(kind)
        if (!file.exists() || !file.isFile) return false
        val deleted = file.delete()
        if (deleted && (normKind == "clip" || normKind == "snapshot")) {
            val existingClips = clipsDir().listFiles()?.asSequence()
                ?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?.map { it.name }?.toSet().orEmpty()
            val existingSnaps = snapshotsDir().listFiles()?.asSequence()
                ?.filter { it.isFile && !it.name.endsWith(".tmp") }
                ?.map { it.name }?.toSet().orEmpty()
            val updated = loadEventsLocked().mapNotNull { ev ->
                when {
                    normKind == "clip" && ev.clipFilename == filename -> {
                        val cleared = ev.copy(clipFilename = null, durationSec = 0, sizeBytes = 0L)
                        if (cleared.snapshotFilename != null && cleared.snapshotFilename in existingSnaps) {
                            cleared
                        } else {
                            null
                        }
                    }
                    normKind == "snapshot" && ev.snapshotFilename == filename -> {
                        val cleared = ev.copy(snapshotFilename = null)
                        if (cleared.clipFilename != null && cleared.clipFilename in existingClips) {
                            cleared
                        } else {
                            null
                        }
                    }
                    else -> ev
                }
            }
            saveEventsLocked(updated)
        }
        return deleted
    }

    @Synchronized
    fun hasRoomForNewRecording(capBytes: Long): Boolean {
        if (capBytes <= 0L) return false
        val free = freeDiskBytes()
        if (free <= 0L || free < minFreeDiskReserveBytes) return false
        return totalUsedBytes() <= capBytes
    }

    @Synchronized
    fun enforceRetention(
        capBytes: Long,
        timelapseRetentionDays: Int,
        eventRetentionDays: Int,
        protectedFilenames: Set<String> = emptySet()
    ): Long {
        val now = nowMs()
        val timelapseCutoff = now - TimeUnit.DAYS.toMillis(timelapseRetentionDays.coerceAtLeast(1).toLong())
        val eventCutoff = now - TimeUnit.DAYS.toMillis(eventRetentionDays.coerceAtLeast(1).toLong())

        var freed = 0L

        // Camada 1: expiração por idade (timelapse curto vs eventos mais longos) e .tmp órfãos > 1h
        freed += deleteOlderThan(timelapseDir(), timelapseCutoff, protectedFilenames)
        freed += deleteOlderThan(clipsDir(), eventCutoff, protectedFilenames)
        freed += deleteOlderThan(snapshotsDir(), eventCutoff, protectedFilenames)
        val tmpCutoff = now - TimeUnit.HOURS.toMillis(1L)
        freed += deleteStaleTemps(timelapseDir(), tmpCutoff, protectedFilenames)
        freed += deleteStaleTemps(clipsDir(), tmpCutoff, protectedFilenames)
        freed += deleteStaleTemps(snapshotsDir(), tmpCutoff, protectedFilenames)

        // Camada 2: teto de cota e reserva mínima de disco livre
        // Prioriza purgar timelapses de rotina (mais antigos primeiro) antes de clipes/snapshots de eventos
        var used = totalUsedBytes()
        var free = freeDiskBytes()
        if (used > capBytes || free < minFreeDiskReserveBytes) {
            val timelapseCandidates = listFilesSortedOldest(timelapseDir())
            val eventCandidates = (
                listFilesSortedOldest(clipsDir()) +
                    listFilesSortedOldest(snapshotsDir())
                ).sortedBy { it.lastModified() }
            val candidates = timelapseCandidates + eventCandidates

            for (f in candidates) {
                if (used <= capBytes && free >= minFreeDiskReserveBytes) break
                if (f.name in protectedFilenames) continue
                val len = f.length()
                if (f.delete()) {
                    used -= len
                    free += len
                    freed += len
                }
            }
        }

        pruneOrphanEventsLocked(eventCutoff)
        return freed
    }

    @Synchronized
    fun totalUsedBytes(): Long {
        val dirs = listOf(clipsDir(), timelapseDir(), snapshotsDir())
        return dirs.sumOf { dir ->
            dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        }
    }

    fun freeDiskBytes(): Long = freeSpaceProvider(rootDir)

    data class Counts(val clips: Int, val timelapses: Int)

    @Synchronized
    fun counts(): Counts = Counts(
        clips = clipsDir().listFiles()?.count { it.isFile && !it.name.endsWith(".tmp") } ?: 0,
        timelapses = timelapseDir().listFiles()?.count { it.isFile && !it.name.endsWith(".tmp") } ?: 0
    )

    private fun deleteStaleTemps(dir: File, cutoffMs: Long, protect: Set<String>): Long {
        var freed = 0L
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") }.orEmpty()
        for (f in files) {
            if (f.name in protect) continue
            if (f.lastModified() in 1L until cutoffMs) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        return freed
    }

    private fun deleteOlderThan(dir: File, cutoffMs: Long, protect: Set<String>): Long {
        var freed = 0L
        val files = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()
        for (f in files) {
            if (f.name in protect) continue
            if (f.lastModified() in 1L until cutoffMs) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        return freed
    }

    private fun listFilesSortedOldest(dir: File): List<File> =
        dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sortedBy { it.lastModified() }.orEmpty()

    private fun pruneOrphanEventsLocked(eventCutoffMs: Long) {
        val current = loadEventsLocked()
        if (current.isEmpty()) return
        val existingClips = clipsDir().listFiles()?.asSequence()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.map { it.name }?.toSet().orEmpty()
        val existingSnaps = snapshotsDir().listFiles()?.asSequence()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.map { it.name }?.toSet().orEmpty()
        val pruned = current.mapNotNull { ev ->
            if (ev.timestampMs < eventCutoffMs) return@mapNotNull null
            val hasFileRefs = ev.clipFilename != null || ev.snapshotFilename != null
            if (!hasFileRefs) return@mapNotNull ev
            val hasClip = ev.clipFilename != null && ev.clipFilename in existingClips
            val hasSnap = ev.snapshotFilename != null && ev.snapshotFilename in existingSnaps
            if (!hasClip && !hasSnap) return@mapNotNull null
            ev.copy(
                clipFilename = if (hasClip) ev.clipFilename else null,
                durationSec = if (hasClip) ev.durationSec else 0,
                sizeBytes = if (hasClip) ev.sizeBytes else 0L,
                snapshotFilename = if (hasSnap) ev.snapshotFilename else null
            )
        }
        if (pruned != current) {
            saveEventsLocked(pruned)
        }
    }

    private fun loadEventsLocked(): List<CameraEventRecord> {
        val f = eventsFile()
        if (!f.exists() || f.length() == 0L) {
            unquarantinedCorruptEvents = false
            return emptyList()
        }
        return try {
            val loaded = json.decodeFromString<List<CameraEventRecord>>(f.readText())
            unquarantinedCorruptEvents = false
            loaded
        } catch (_: Throwable) {
            val backup = File(f.parentFile, "events.json.corrupt.${nowMs()}")
            val quarantined = runCatching {
                Files.move(f.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
            unquarantinedCorruptEvents = !quarantined
            emptyList()
        }
    }

    private fun saveEventsLocked(events: List<CameraEventRecord>) {
        if (unquarantinedCorruptEvents) {
            throw IllegalStateException("events.json corrompido nao pode ser sobrescrito sem backup")
        }
        val f = eventsFile()
        val tmp = File(f.parentFile, "events.json.tmp")
        try {
            tmp.writeText(json.encodeToString(events))
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun ensureDirs(dir: File) {
        dir.mkdirs()
        File(dir, "clips").mkdirs()
        File(dir, "timelapse").mkdirs()
        File(dir, "snapshots").mkdirs()
    }

    companion object {
        private val FILENAME_REGEX = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")
        private const val MAX_EVENTS = 500
    }
}
