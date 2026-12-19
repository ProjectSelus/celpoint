package com.celpoint.core.common.model

import kotlinx.serialization.Serializable

@Serializable
data class VaultStatusDto(
    val unlocked: Boolean,
    val activeVolumePath: String,
    val usedBytes: Long,
    val quotaBytes: Long,
    val freeDiskBytes: Long,
    val fileCount: Int,
    val webDavBytesIn: Long,
    val webDavBytesOut: Long
)

@Serializable
data class VaultItemDto(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val mimeType: String,
    val etag: String
)

@Serializable
data class VaultListResponse(
    val path: String,
    val items: List<VaultItemDto>,
    val status: VaultStatusDto
)

@Serializable
data class VaultUnlockRequest(
    val password: String
)

@Serializable
data class VaultMkdirRequest(
    val path: String
)

@Serializable
data class VaultMoveRequest(
    val srcPath: String,
    val destPath: String,
    val overwrite: Boolean = true
)

@Serializable
data class VaultQuotaUpdateRequest(
    val quotaBytes: Long
)
