package com.celpoint.feature.vault

import com.celpoint.core.common.model.VaultItemDto
import com.celpoint.core.common.model.VaultStatusDto
import com.celpoint.core.security.ChunkedVaultCipher
import com.celpoint.core.security.VaultKeyManager
import com.celpoint.core.security.VaultSizeLimitExceededException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VaultQuotaExceededException(message: String) : RuntimeException(message)
class VaultInvalidPathException(message: String) : IllegalArgumentException(message)
class VaultConflictException(message: String) : IllegalStateException(message)
class VaultPreconditionFailedException(message: String) : IllegalStateException(message)
class VaultNotFoundException(message: String) : NoSuchElementException(message)
class VaultMethodNotAllowedException(message: String) : IllegalStateException(message)

class VaultRepository(
    private val vaultRoot: File,
    private val keyManager: VaultKeyManager,
    @Volatile var quotaBytes: Long = DEFAULT_QUOTA_BYTES,
    private val minFreeDiskReserveBytes: Long = 0L,
    private val onQuotaChanged: ((Long) -> Unit)? = null
) {
    private val filesRoot = File(vaultRoot, "files").apply { mkdirs() }
    private val stagingRoot = File(vaultRoot, ".staging").apply { mkdirs() }
    private val filesRootCanonical = filesRoot.canonicalFile.toPath()

    private val bytesIn = AtomicLong(0L)
    private val bytesOut = AtomicLong(0L)
    private val usedDiskBytes = AtomicLong(0L)
    private val fileCount = AtomicInteger(0)
    private val mutationLock = Any()

    init {
        recomputeCounters()
    }

    companion object {
        const val DEFAULT_QUOTA_BYTES = 10L * 1024L * 1024L * 1024L
        private const val ENC_EXT = ".cpv"

        private val MIME_MAP = mapOf(
            "txt" to "text/plain; charset=utf-8",
            "md" to "text/markdown; charset=utf-8",
            "log" to "text/plain; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "xml" to "application/xml; charset=utf-8",
            "csv" to "text/csv; charset=utf-8",
            "html" to "text/html; charset=utf-8",
            "htm" to "text/html; charset=utf-8",
            "pdf" to "application/pdf",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "svg" to "image/svg+xml",
            "js" to "application/javascript; charset=utf-8",
            "mp4" to "video/mp4",
            "webm" to "video/webm",
            "mkv" to "video/x-matroska",
            "mp3" to "audio/mpeg",
            "wav" to "audio/wav",
            "zip" to "application/zip"
        )
    }

    fun recordBytesIn(n: Long) {
        if (n > 0L) bytesIn.addAndGet(n)
    }

    fun recordBytesOut(n: Long) {
        if (n > 0L) bytesOut.addAndGet(n)
    }

    fun requireUnlocked() {
        keyManager.requireKey()
    }

    fun updateQuota(newQuotaBytes: Long): Long {
        require(newQuotaBytes >= 1024L * 1024L) { "A cota minima do cofre e de 1 MB." }
        quotaBytes = newQuotaBytes
        onQuotaChanged?.invoke(newQuotaBytes)
        return quotaBytes
    }

    fun normalizeRelativePath(raw: String): String {
        if (raw.contains('\u0000') || raw.contains('\\')) {
            throw VaultInvalidPathException("Caminho invalido.")
        }
        val trimmed = raw.trim().trim('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        for (seg in segments) {
            if (seg == "." || seg == ".." || seg.any { it.code < 32 }) {
                throw VaultInvalidPathException("Segmento de caminho invalido: $seg")
            }
            if (seg.endsWith(ENC_EXT, ignoreCase = true)) {
                throw VaultInvalidPathException("Extensao reservada nao permitida: $seg")
            }
        }
        return segments.joinToString("/")
    }

    fun status(): VaultStatusDto = VaultStatusDto(
        unlocked = keyManager.isUnlocked(),
        activeVolumePath = filesRoot.absolutePath,
        usedBytes = usedDiskBytes.get(),
        quotaBytes = quotaBytes,
        freeDiskBytes = filesRoot.usableSpace,
        fileCount = fileCount.get(),
        webDavBytesIn = bytesIn.get(),
        webDavBytesOut = bytesOut.get()
    )

    fun stat(rawPath: String): VaultItemDto? {
        val rel = normalizeRelativePath(rawPath)
        if (rel.isEmpty()) {
            return VaultItemDto(
                name = "",
                path = "",
                isDirectory = true,
                sizeBytes = 0L,
                lastModifiedMs = filesRoot.lastModified(),
                mimeType = "inode/directory",
                etag = computeEtag("dir", 0L, filesRoot.lastModified())
            )
        }
        val dirFile = resolveDiskNode(rel, isDir = true)
        if (dirFile.exists() && dirFile.isDirectory) {
            return toItemDto(rel, dirFile, isDirectory = true)
        }
        val encFile = resolveDiskNode(rel, isDir = false)
        if (encFile.exists() && encFile.isFile) {
            return toItemDto(rel, encFile, isDirectory = false)
        }
        return null
    }

    fun list(rawPath: String): List<VaultItemDto> {
        val rel = normalizeRelativePath(rawPath)
        val targetDir = if (rel.isEmpty()) filesRoot else resolveDiskNode(rel, isDir = true)
        if (!targetDir.exists() || !targetDir.isDirectory) {
            throw VaultNotFoundException("Pasta nao encontrada: /$rel")
        }
        val children = targetDir.listFiles()?.toList().orEmpty()
        val items = mutableListOf<VaultItemDto>()
        for (child in children) {
            val childName = child.name
            if (child.isDirectory) {
                val childRel = if (rel.isEmpty()) childName else "$rel/$childName"
                items.add(toItemDto(childRel, child, isDirectory = true))
            } else if (child.isFile && childName.endsWith(ENC_EXT)) {
                val logicalName = childName.removeSuffix(ENC_EXT)
                val childRel = if (rel.isEmpty()) logicalName else "$rel/$logicalName"
                items.add(toItemDto(childRel, child, isDirectory = false))
            }
        }
        return items.sortedWith(compareBy<VaultItemDto> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    fun createDirectory(rawPath: String): VaultItemDto {
        val rel = normalizeRelativePath(rawPath)
        if (rel.isEmpty()) {
            throw VaultMethodNotAllowedException("A pasta raiz ja existe.")
        }
        synchronized(mutationLock) {
            val existingFile = resolveDiskNode(rel, isDir = false)
            if (existingFile.exists()) {
                throw VaultMethodNotAllowedException("Ja existe um arquivo com este nome.")
            }
            val targetDir = resolveDiskNode(rel, isDir = true)
            if (targetDir.exists()) {
                throw VaultMethodNotAllowedException("A pasta ja existe.")
            }
            val parent = targetDir.parentFile ?: throw VaultConflictException("Pasta pai ausente.")
            if (!parent.exists() || !parent.isDirectory) {
                throw VaultConflictException("Pasta pai nao existe.")
            }
            if (!targetDir.mkdir()) {
                throw IllegalStateException("Falha ao criar pasta /$rel")
            }
            return toItemDto(rel, targetDir, isDirectory = true)
        }
    }

    fun writeFileStream(
        rawPath: String,
        input: InputStream,
        expectedPlainBytes: Long? = null
    ): Pair<VaultItemDto, Boolean> {
        val key = keyManager.requireKey()
        val rel = normalizeRelativePath(rawPath)
        if (rel.isEmpty()) {
            throw VaultMethodNotAllowedException("Nao e possivel gravar arquivo na raiz.")
        }

        val targetEnc: File
        val replacingLen: Long
        val maxAllowedPlainBytes: Long
        synchronized(mutationLock) {
            val asDir = resolveDiskNode(rel, isDir = true)
            if (asDir.exists() && asDir.isDirectory) {
                throw VaultMethodNotAllowedException("O destino e uma pasta.")
            }
            targetEnc = resolveDiskNode(rel, isDir = false)
            val parent = targetEnc.parentFile ?: throw VaultConflictException("Pasta pai ausente.")
            if (!parent.exists() || !parent.isDirectory) {
                throw VaultConflictException("Pasta pai nao existe para /$rel.")
            }

            replacingLen = if (targetEnc.exists() && targetEnc.isFile) targetEnc.length() else 0L
            val quotaHeadroom = (quotaBytes - (usedDiskBytes.get() - replacingLen)).coerceAtLeast(0L)
            val diskHeadroom = (filesRoot.usableSpace - minFreeDiskReserveBytes + replacingLen).coerceAtLeast(0L)
            val effectiveDiskBudget = minOf(quotaHeadroom, diskHeadroom)

            if (expectedPlainBytes != null && expectedPlainBytes >= 0L) {
                val projectedEnc = ChunkedVaultCipher.expectedDiskSize(expectedPlainBytes)
                if (projectedEnc > effectiveDiskBudget) {
                    throw VaultQuotaExceededException("Cota do cofre ou espaco reservado insuficiente.")
                }
            }

            // Conservative streaming cap accounting for header + per-chunk GCM tags
            val overheadMargin = ChunkedVaultCipher.HEADER_SIZE + ChunkedVaultCipher.GCM_TAG_BYTES
            maxAllowedPlainBytes = (effectiveDiskBudget - overheadMargin).coerceAtLeast(0L)
        }

        val tmpFile = File(stagingRoot, "up-${UUID.randomUUID()}$ENC_EXT")
        try {
            val writtenPlain = try {
                ChunkedVaultCipher.encryptStream(
                    input = input,
                    destFile = tmpFile,
                    key = key,
                    maxPlaintextBytes = maxAllowedPlainBytes
                )
            } catch (ex: VaultSizeLimitExceededException) {
                throw VaultQuotaExceededException(ex.message ?: "Cota do cofre excedida.")
            }

            if (expectedPlainBytes != null && writtenPlain != expectedPlainBytes) {
                throw VaultInvalidPathException(
                    "Envio truncado: esperados $expectedPlainBytes bytes, recebidos $writtenPlain."
                )
            }

            synchronized(mutationLock) {
                val currentReplacingLen = if (targetEnc.exists() && targetEnc.isFile) targetEnc.length() else 0L
                val created = !targetEnc.exists()
                val newDiskUsed = usedDiskBytes.get() - currentReplacingLen + tmpFile.length()
                if (newDiskUsed > quotaBytes) {
                    throw VaultQuotaExceededException("Cota do cofre excedida.")
                }
                if (filesRoot.usableSpace - tmpFile.length() + currentReplacingLen < minFreeDiskReserveBytes) {
                    throw VaultQuotaExceededException("Espaco livre minimo do dispositivo atingido.")
                }
                val newFileSize = tmpFile.length()
                moveReplacing(tmpFile, targetEnc)
                usedDiskBytes.set(newDiskUsed)
                if (created) fileCount.incrementAndGet()
                recordBytesIn(writtenPlain)
                return toItemDto(rel, targetEnc, isDirectory = false) to created
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    fun readFileRange(
        rawPath: String,
        start: Long?,
        endInclusive: Long?,
        output: OutputStream
    ): Long {
        val key = keyManager.requireKey()
        val rel = normalizeRelativePath(rawPath)
        if (rel.isEmpty()) throw VaultMethodNotAllowedException("Raiz e uma pasta.")
        val encFile = resolveDiskNode(rel, isDir = false)
        if (!encFile.exists() || !encFile.isFile) {
            throw VaultNotFoundException("Arquivo nao encontrado: /$rel")
        }
        val plainLen = ChunkedVaultCipher.readPlaintextLength(encFile)
        if (plainLen == 0L) {
            if (start != null) {
                throw IllegalArgumentException("Range invalido para arquivo vazio.")
            }
            return ChunkedVaultCipher.decryptRange(encFile, key, 0L, 0L, output)
        }
        val effectiveStart = start ?: 0L
        val effectiveEnd = (endInclusive ?: (plainLen - 1L)).coerceAtMost(plainLen - 1L)
        if (effectiveStart < 0L || effectiveStart >= plainLen || effectiveEnd < effectiveStart) {
            throw IllegalArgumentException("Range invalido: $effectiveStart..$effectiveEnd / $plainLen")
        }
        val sent = ChunkedVaultCipher.decryptRange(encFile, key, effectiveStart, effectiveEnd, output)
        recordBytesOut(sent)
        return sent
    }

    fun delete(rawPath: String) {
        val rel = normalizeRelativePath(rawPath)
        if (rel.isEmpty()) {
            throw VaultMethodNotAllowedException("Nao e permitido excluir a raiz do cofre.")
        }
        synchronized(mutationLock) {
            val dir = resolveDiskNode(rel, isDir = true)
            if (dir.exists() && dir.isDirectory) {
                val (removedBytes, removedFiles) = diskStatsRecursive(dir)
                if (!dir.deleteRecursively()) {
                    throw IllegalStateException("Falha ao remover pasta /$rel.")
                }
                usedDiskBytes.addAndGet(-removedBytes)
                fileCount.addAndGet(-removedFiles)
                return
            }
            val enc = resolveDiskNode(rel, isDir = false)
            if (enc.exists() && enc.isFile) {
                val len = enc.length()
                if (!enc.delete()) {
                    throw IllegalStateException("Falha ao remover arquivo /$rel.")
                }
                usedDiskBytes.addAndGet(-len)
                fileCount.decrementAndGet()
                return
            }
            throw VaultNotFoundException("Recurso nao encontrado: /$rel")
        }
    }

    fun move(rawSrc: String, rawDest: String, overwrite: Boolean): Pair<VaultItemDto, Boolean> {
        val srcRel = normalizeRelativePath(rawSrc)
        val destRel = normalizeRelativePath(rawDest)
        if (srcRel.isEmpty() || destRel.isEmpty()) {
            throw VaultMethodNotAllowedException("Operacao invalida na raiz.")
        }
        synchronized(mutationLock) {
            if (srcRel == destRel) {
                val existing = stat(srcRel) ?: throw VaultNotFoundException("Origem nao encontrada.")
                return existing to false
            }

            val srcItem = stat(srcRel) ?: throw VaultNotFoundException("Origem nao encontrada: /$srcRel")
            if (srcItem.isDirectory && destRel.startsWith("$srcRel/")) {
                throw VaultConflictException("Nao e possivel mover uma pasta para dentro dela mesma.")
            }

            val destParentRel = destRel.substringBeforeLast('/', "")
            val destParent = if (destParentRel.isEmpty()) filesRoot else resolveDiskNode(destParentRel, isDir = true)
            if (!destParent.exists() || !destParent.isDirectory) {
                throw VaultConflictException("Pasta pai de destino nao existe.")
            }

            val existingDest = stat(destRel)
            if (existingDest != null && !overwrite) {
                throw VaultPreconditionFailedException("Destino ja existe e Overwrite=F.")
            }

            val srcDisk = resolveDiskNode(srcRel, isDir = srcItem.isDirectory)
            val destDisk = resolveDiskNode(destRel, isDir = srcItem.isDirectory)

            // Stage existing destination so a failed move never loses destination data
            var stagedBackup: File? = null
            var backupBytes = 0L
            var backupFiles = 0
            if (existingDest != null) {
                val existingDisk = resolveDiskNode(destRel, isDir = existingDest.isDirectory)
                val stats = diskStatsRecursive(existingDisk)
                backupBytes = stats.first
                backupFiles = stats.second
                val backup = File(stagingRoot, "bak-${UUID.randomUUID()}")
                moveReplacing(existingDisk, backup)
                stagedBackup = backup
            }

            try {
                moveReplacing(srcDisk, destDisk)
                stagedBackup?.deleteRecursively()
                if (backupFiles > 0 || backupBytes > 0L) {
                    usedDiskBytes.addAndGet(-backupBytes)
                    fileCount.addAndGet(-backupFiles)
                }
            } catch (t: Throwable) {
                if (stagedBackup != null && stagedBackup.exists() && !destDisk.exists()) {
                    val existingDisk = resolveDiskNode(destRel, isDir = existingDest!!.isDirectory)
                    runCatching { moveReplacing(stagedBackup, existingDisk) }
                }
                throw t
            }

            val moved = stat(destRel) ?: throw IllegalStateException("Falha ao finalizar movimentacao.")
            return moved to (existingDest == null)
        }
    }

    fun copy(rawSrc: String, rawDest: String, overwrite: Boolean): Pair<VaultItemDto, Boolean> {
        val srcRel = normalizeRelativePath(rawSrc)
        val destRel = normalizeRelativePath(rawDest)
        if (srcRel.isEmpty() || destRel.isEmpty()) {
            throw VaultMethodNotAllowedException("Operacao invalida na raiz.")
        }
        synchronized(mutationLock) {
            val srcItem = stat(srcRel) ?: throw VaultNotFoundException("Origem nao encontrada: /$srcRel")
            if (srcItem.isDirectory && destRel.startsWith("$srcRel/")) {
                throw VaultConflictException("Nao e possivel copiar uma pasta para dentro dela mesma.")
            }

            val destParentRel = destRel.substringBeforeLast('/', "")
            val destParent = if (destParentRel.isEmpty()) filesRoot else resolveDiskNode(destParentRel, isDir = true)
            if (!destParent.exists() || !destParent.isDirectory) {
                throw VaultConflictException("Pasta pai de destino nao existe.")
            }

            val existingDest = stat(destRel)
            if (existingDest != null && !overwrite) {
                throw VaultPreconditionFailedException("Destino ja existe e Overwrite=F.")
            }

            val srcDisk = resolveDiskNode(srcRel, isDir = srcItem.isDirectory)
            val (copyDiskSize, copyFileCount) = diskStatsRecursive(srcDisk)
            val replacedStats = existingDest?.let {
                diskStatsRecursive(resolveDiskNode(destRel, isDir = it.isDirectory))
            } ?: (0L to 0)

            val projectedUsed = usedDiskBytes.get() - replacedStats.first + copyDiskSize
            if (projectedUsed > quotaBytes) {
                throw VaultQuotaExceededException("Cota do cofre excedida ao copiar.")
            }
            if (filesRoot.usableSpace - copyDiskSize + replacedStats.first < minFreeDiskReserveBytes) {
                throw VaultQuotaExceededException("Espaco livre minimo do dispositivo atingido.")
            }

            if (existingDest != null) {
                delete(destRel)
            }
            val destDisk = resolveDiskNode(destRel, isDir = srcItem.isDirectory)
            if (srcItem.isDirectory) {
                if (!srcDisk.copyRecursively(destDisk, overwrite = true)) {
                    throw IllegalStateException("Falha ao copiar pasta para /$destRel.")
                }
            } else {
                srcDisk.copyTo(destDisk, overwrite = true)
            }
            usedDiskBytes.addAndGet(copyDiskSize)
            fileCount.addAndGet(copyFileCount)
            val copied = stat(destRel) ?: throw IllegalStateException("Falha ao concluir copia.")
            return copied to (existingDest == null)
        }
    }

    fun mimeTypeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MIME_MAP[ext] ?: "application/octet-stream"
    }

    private fun resolveDiskNode(normalizedRel: String, isDir: Boolean): File {
        val candidate = if (isDir) {
            File(filesRoot, normalizedRel)
        } else {
            File(filesRoot, "$normalizedRel$ENC_EXT")
        }
        val canonical = candidate.canonicalFile.toPath()
        if (!canonical.startsWith(filesRootCanonical)) {
            throw VaultInvalidPathException("Acesso fora do cofre bloqueado.")
        }
        return candidate
    }

    private fun toItemDto(relPath: String, diskFile: File, isDirectory: Boolean): VaultItemDto {
        val name = relPath.substringAfterLast('/')
        val size = if (isDirectory) {
            0L
        } else {
            runCatching { ChunkedVaultCipher.readPlaintextLength(diskFile) }.getOrDefault(0L)
        }
        val mod = diskFile.lastModified()
        return VaultItemDto(
            name = name,
            path = relPath,
            isDirectory = isDirectory,
            sizeBytes = size,
            lastModifiedMs = mod,
            mimeType = if (isDirectory) "inode/directory" else mimeTypeFor(name),
            etag = computeEtag(relPath, size, mod)
        )
    }

    private fun computeEtag(path: String, size: Long, lastMod: Long): String =
        "\"${Integer.toHexString(path.hashCode())}-$size-$lastMod\""

    private fun recomputeCounters() {
        // Clean leftover staging temp files from an unexpected shutdown
        stagingRoot.listFiles()?.forEach { it.deleteRecursively() }
        val (bytes, count) = diskStatsRecursive(filesRoot)
        usedDiskBytes.set(bytes)
        fileCount.set(count)
    }

    private fun diskStatsRecursive(node: File): Pair<Long, Int> {
        if (!node.exists()) return 0L to 0
        if (node.isFile) {
            return if (node.name.endsWith(ENC_EXT)) node.length() to 1 else 0L to 0
        }
        var bytes = 0L
        var files = 0
        node.walkTopDown().forEach { f ->
            if (f.isFile && f.name.endsWith(ENC_EXT)) {
                bytes += f.length()
                files++
            }
        }
        return bytes to files
    }

    private fun moveReplacing(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            if (dst.exists()) {
                dst.deleteRecursively()
            }
            if (!src.renameTo(dst)) {
                if (!src.copyRecursively(dst, overwrite = true)) {
                    throw IllegalStateException("Falha ao mover arquivo no cofre.")
                }
                src.deleteRecursively()
            }
        }
    }
}
