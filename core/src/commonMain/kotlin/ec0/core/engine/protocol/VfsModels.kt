/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Virtual Filesystem (VFS) wire models for scoped phone-storage browsing and
 * chunked file transfer between paired desktop and Android devices.
 *
 * Flow: desktop sends `vfs_list` / `vfs_download` / `vfs_upload`; phone replies
 * with `vfs_dir` / streamed `vfs_chunk` / `vfs_upload_ack` or `vfs_error`.
 */
package ec0.core.engine.protocol

import kotlinx.serialization.Serializable

object VfsProtocol {
    const val CATEGORY_VFS: String = "vfs"
    const val CMD_VFS_LIST: String = "vfs_list"
    const val INFO_VFS_DIR: String = "vfs_dir"
    const val CMD_VFS_DOWNLOAD: String = "vfs_download"
    const val CMD_VFS_UPLOAD: String = "vfs_upload"
    const val INFO_VFS_UPLOAD_ACK: String = "vfs_upload_ack"
    const val INFO_VFS_CHUNK: String = "vfs_chunk"
    const val INFO_VFS_ERROR: String = "vfs_error"
    const val INFO_VFS_ROOTS: String = "vfs_roots"

    /** Bounded per-entry thumbnail text size (~12 KiB decoded JPEG/WebP). */
    const val MAX_THUMB_B64_CHARS: Int = 16_384
}

@Serializable
data class VfsListRequest(val path: String)

@Serializable
data class VfsEntryDto(
    val name: String,
    val isDir: Boolean,
    val size: Long = 0,
    val thumbB64: String? = null,
    val mimeHint: String? = null,
)

@Serializable
data class VfsDirReply(
    val path: String,
    val entries: List<VfsEntryDto>,
)

@Serializable
data class VfsDownloadRequest(val path: String)

@Serializable
data class VfsChunkReply(
    val path: String,
    val offset: Long,
    val eof: Boolean,
    /** Base64 of the chunk bytes (offset-ordered, duplicates tolerated). */
    val bufferB64: String,
)

@Serializable
data class VfsErrorReply(
    val path: String? = null,
    val message: String,
)

