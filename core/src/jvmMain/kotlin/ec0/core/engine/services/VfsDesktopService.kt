/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * B6 — desktop VFS service: sends browse/download requests to the phone's
 * VFS receiver and consumes the replies (vfs_dir → listing state,
 * vfs_chunk → download assembler, vfs_error → honest error state).
 *
 * HANDOFF (protected file): the reply routing one-liner
 * `if (vfsDesktopService.handleControlEnvelope(envelope)) return` belongs in
 * Ec0EngineNode's dispatch chain (Ec0EngineNode.kt:696-703) — agent-0 applies
 * it when merging (same pattern as the Slice-9 service registrations).
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.TokenBucketRateLimiter
import ec0.core.engine.protocol.VfsDirReply
import ec0.core.engine.protocol.VfsPathGuard
import ec0.core.engine.protocol.VfsProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

class VfsDesktopService(
    private val destinationDir: java.nio.file.Path = java.io.File(
        System.getProperty("user.home", "."), "Downloads",
    ).toPath(),
    /** Bounded in-memory assembly per download (walled-garden cap). */
    private val maxDownloadBytes: Long = DownloadChunkAssembler.DEFAULT_MAX_BYTES,
    /** vfs reply limiter — a compromised peer cannot flood the assembler/disk. */
    private val replyLimiter: TokenBucketRateLimiter = TokenBucketRateLimiter(
        capacityPerPeer = DEFAULT_REPLY_BURST,
        refillPerSecond = DEFAULT_REPLY_REFILL_PER_SECOND,
    ),
) {
    companion object {
        const val DEFAULT_REPLY_BURST: Long = 512
        const val DEFAULT_REPLY_REFILL_PER_SECOND: Long = 256

        private val HANDLED_REPLY_TYPES = setOf(
            VfsProtocol.INFO_VFS_DIR,
            VfsProtocol.INFO_VFS_CHUNK,
            VfsProtocol.INFO_VFS_UPLOAD_ACK,
            VfsProtocol.INFO_VFS_ERROR,
        )
    }

    private val json = Json { ignoreUnknownKeys = true }

    private class DiskDownloadSession(
        val targetPath: java.nio.file.Path,
        val partPath: java.nio.file.Path,
        val maxBytes: Long,
    ) : java.io.Closeable {
        private val raf: java.io.RandomAccessFile
        private val writtenRanges = mutableListOf<LongRange>()
        private var eofTotalLength: Long? = null
        var totalBytes: Long = 0L
            private set
        var overflowed: Boolean = false
            private set

        init {
            partPath.toAbsolutePath().parent?.let { java.nio.file.Files.createDirectories(it) }
            java.nio.file.Files.deleteIfExists(partPath)
            raf = java.io.RandomAccessFile(partPath.toFile(), "rw")
        }

        private fun recordRange(start: Long, endExclusive: Long) {
            if (endExclusive <= start) return
            var newStart = start
            var newEnd = endExclusive - 1L
            val iter = writtenRanges.iterator()
            while (iter.hasNext()) {
                val r = iter.next()
                if (r.last + 1L >= newStart && r.first <= newEnd + 1L) {
                    newStart = minOf(newStart, r.first)
                    newEnd = maxOf(newEnd, r.last)
                    iter.remove()
                }
            }
            writtenRanges.add(newStart..newEnd)
            writtenRanges.sortBy { it.first }
        }

        @Synchronized
        fun write(offset: Long, chunk: ByteArray, eof: Boolean) {
            if (overflowed) return
            val end = offset + chunk.size.toLong()
            if (offset < 0L || end > maxBytes) {
                overflowed = true
                return
            }
            if (chunk.isNotEmpty()) {
                raf.seek(offset)
                raf.write(chunk)
                recordRange(offset, end)
                if (end > totalBytes) totalBytes = end
            }
            if (eof) {
                eofTotalLength = maxOf(eofTotalLength ?: 0L, end)
            }
        }

        @Synchronized
        fun isComplete(): Boolean {
            if (overflowed) return false
            val expectedLen = eofTotalLength ?: return false
            if (expectedLen == 0L) return true
            val first = writtenRanges.firstOrNull() ?: return false
            return first.first == 0L && first.last + 1L >= expectedLen
        }

        @Synchronized
        fun finalizeToTarget(): java.nio.file.Path {
            raf.fd.sync()
            raf.close()
            try {
                java.nio.file.Files.move(
                    partPath,
                    targetPath,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                java.nio.file.Files.move(
                    partPath,
                    targetPath,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            return targetPath
        }

        @Synchronized
        fun abort() {
            runCatching { raf.close() }
            runCatching { java.nio.file.Files.deleteIfExists(partPath) }
        }

        override fun close() {
            runCatching { raf.close() }
        }
    }

    private val activeDiskDownload = java.util.concurrent.atomic.AtomicReference<DiskDownloadSession?>(null)
    private val _browseState = MutableStateFlow<VfsDirReply?>(null)
    val browseState: StateFlow<VfsDirReply?> = _browseState.asStateFlow()

    private val _downloadBytes = MutableStateFlow<Pair<String, ByteArray>?>(null)
    val downloadBytes: StateFlow<Pair<String, ByteArray>?> = _downloadBytes.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _lastDownloadedPath = MutableStateFlow<String?>(null)
    val lastDownloadedPath: StateFlow<String?> = _lastDownloadedPath.asStateFlow()

    private val _lastUploadedPath = MutableStateFlow<String?>(null)
    val lastUploadedPath: StateFlow<String?> = _lastUploadedPath.asStateFlow()

    /** Dropped reply counter (rate-limit) — honest telemetry for the UI. */
    val droppedReplyCount: Long
        get() = droppedReplies.get()

    private val droppedReplies = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var downloadPath: String? = null

    private val downloadAwaitLock = java.util.concurrent.locks.ReentrantLock()
    private val pendingBrowseByPath = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<java.util.concurrent.CompletableFuture<VfsDirReply?>>>()
    private val pendingDownloadFuture = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<ByteArray?>?>(null)

    /** Builds the vfs_list request body (cmdBody JSON element). */
    fun buildListBody(path: String): JsonObject = buildJsonObject { put("path", path) }

    /** Builds the vfs_download request body. */
    fun buildDownloadBody(path: String): JsonObject = buildJsonObject { put("path", path) }

    private fun normalizeVfsKey(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        return "/" + trimmed.trim('/')
    }

    /**
     * Sends a `vfs_list` request and suspends/blocks the calling worker thread
     * until the matching `vfs_dir` reply arrives from the phone (or [timeoutMs] expires).
     * Used by the loopback WebDAV server (`PROPFIND`) so Dolphin/Nautilus never read stale listings.
     */
    fun browseAndAwait(
        sender: (cmdType: String, body: JsonObject) -> Unit,
        path: String,
        timeoutMs: Long = 5_000L,
    ): VfsDirReply? {
        val key = normalizeVfsKey(path)
        val future = java.util.concurrent.CompletableFuture<VfsDirReply?>()
        val list = pendingBrowseByPath.computeIfAbsent(key) { java.util.concurrent.CopyOnWriteArrayList() }
        list.add(future)
        return try {
            browse(sender, key)
            future.get(timeoutMs.coerceIn(500L, 30_000L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        } finally {
            list.remove(future)
            if (list.isEmpty()) pendingBrowseByPath.remove(key, list)
        }
    }

    /**
     * Sends a `vfs_download` request and blocks (serialized per service instance so
     * concurrent WebDAV `GET` calls never interleave chunks in the single assembler)
     * until the final EOF chunk is assembled or [timeoutMs] expires.
     */
    fun downloadAndAwait(
        sender: (cmdType: String, body: JsonObject) -> Unit,
        path: String,
        timeoutMs: Long = 15_000L,
    ): ByteArray? {
        downloadAwaitLock.lock()
        val future = java.util.concurrent.CompletableFuture<ByteArray?>()
        pendingDownloadFuture.set(future)
        return try {
            download(sender, normalizeVfsKey(path))
            future.get(timeoutMs.coerceIn(1_000L, 60_000L), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        } finally {
            pendingDownloadFuture.compareAndSet(future, null)
            downloadAwaitLock.unlock()
        }
    }

    /** Sends a browse request over the injected sender; writes the pending path. */
    fun browse(sender: (cmdType: String, body: JsonObject) -> Unit, path: String) {
        _error.value = null
        sender(VfsProtocol.CMD_VFS_LIST, buildListBody(path))
    }

    /** Sends a download request; chunks accumulate into the assembler. */
    fun download(sender: (cmdType: String, body: JsonObject) -> Unit, path: String) {
        _error.value = null
        resetAssembler()
        downloadPath = path
        sender(VfsProtocol.CMD_VFS_DOWNLOAD, buildDownloadBody(path))
    }

    /**
     * Streams a local desktop file into a granted phone directory using 48 KiB
     * chunked `vfs_upload` commands. Enforces the 64 MiB VFS upload cap locally
     * as well as on the phone responder.
     */
    fun upload(
        sender: (cmdType: String, body: JsonObject) -> Unit,
        remoteDirPath: String,
        localFile: java.io.File,
        chunkSizeBytes: Int = VfsPhoneService.DEFAULT_CHUNK_BYTES,
    ): Boolean {
        _error.value = null
        if (!localFile.exists() || !localFile.isFile) {
            _error.value = "Selected file does not exist"
            return false
        }
        val fileLen = localFile.length()
        if (fileLen > VfsPhoneService.DEFAULT_MAX_UPLOAD_BYTES) {
            _error.value = "File exceeds ${VfsPhoneService.DEFAULT_MAX_UPLOAD_BYTES / (1024 * 1024)} MB VFS upload cap"
            return false
        }
        val safeName = VfsPathGuard.safeDownloadFileName(localFile.name) ?: run {
            _error.value = "Unsafe filename for VFS upload"
            return false
        }
        val cleanDir = remoteDirPath.trimEnd('/').ifEmpty { "/Downloads" }
        val remoteTarget = "$cleanDir/$safeName"
        val encoder = Base64.getEncoder()
        val buf = ByteArray(chunkSizeBytes.coerceIn(1024, 64 * 1024))
        localFile.inputStream().use { input ->
            var offset = 0L
            if (fileLen == 0L) {
                sender(
                    VfsProtocol.CMD_VFS_UPLOAD,
                    buildJsonObject {
                        put("path", remoteTarget)
                        put("offset", 0L)
                        put("eof", true)
                        put("buffer_b64", "")
                    },
                )
                return true
            }
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                val nextOffset = offset + read
                val eof = nextOffset >= fileLen
                val slice = if (read == buf.size) buf else buf.copyOf(read)
                sender(
                    VfsProtocol.CMD_VFS_UPLOAD,
                    buildJsonObject {
                        put("path", remoteTarget)
                        put("offset", offset)
                        put("eof", eof)
                        put("buffer_b64", encoder.encodeToString(slice))
                    },
                )
                offset = nextOffset
                if (eof) break
            }
        }
        return true
    }

    private fun resetAssembler() {
        activeDiskDownload.getAndSet(null)?.abort()
    }

    /**
     * Envelope dispatch hook — returns true when the envelope was a VFS reply
     * (registered in Ec0EngineNode's chain via the control-envelope interceptor).
     *
     * Walled-garden hardening: every reply is rate-limited; the landed file is
     * name-sanitized via [VfsPathGuard.safeDownloadFileName] AND verified with a
     * canonical-path containment check against [destinationDir] before any write;
     * assembler overflow (a peer streaming an unbounded "download") fails the
     * download honestly instead of growing the heap.
     */
    fun handleControlEnvelope(envelope: Ec0Envelope): Boolean {
        val bodyType = envelope.bodyType ?: envelope.msgType
        if (bodyType !in HANDLED_REPLY_TYPES) {
            return false
        }
        if (!replyLimiter.tryAcquire("vfs-replies", units = 1)) {
            droppedReplies.incrementAndGet()
            return true
        }
        val body = envelope.innerBodyObject ?: (envelope.msgBody as? JsonObject) ?: return true
        return when (bodyType) {
            VfsProtocol.INFO_VFS_DIR -> {
                val path = (body["path"] as? JsonPrimitive)?.content ?: return true
                val entries = (body["entries"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { entry ->
                    val obj = entry as? JsonObject ?: return@mapNotNull null
                    val thumb = (obj["thumb_b64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.takeIf { it.isNotBlank() && it.length <= VfsProtocol.MAX_THUMB_B64_CHARS }
                    val mime = (obj["mime_hint"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(64)
                    ec0.core.engine.protocol.VfsEntryDto(
                        name = (obj["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null,
                        isDir = (obj["is_dir"] as? JsonPrimitive)?.content == "true" ||
                            (obj["is_dir"] as? JsonPrimitive)?.content == "1",
                        size = (obj["size"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0,
                        thumbB64 = thumb,
                        mimeHint = mime,
                    )
                } ?: emptyList()
                val reply = ec0.core.engine.protocol.VfsDirReply(path = path, entries = entries)
                _browseState.value = reply
                val key = normalizeVfsKey(path)
                pendingBrowseByPath.remove(key)?.forEach { it.complete(reply) }
                // Also resolve "/" waiters if phone normalized empty path to "/" or vice versa
                if (key == "/") {
                    pendingBrowseByPath.remove("")?.forEach { it.complete(reply) }
                }
                true
            }
            VfsProtocol.INFO_VFS_UPLOAD_ACK -> {
                val uploaded = (body["path"] as? JsonPrimitive)?.content
                if (!uploaded.isNullOrBlank()) {
                    _lastUploadedPath.value = uploaded
                }
                true
            }
            VfsProtocol.INFO_VFS_CHUNK -> {
                val offset = (body["offset"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
                val eof = (body["eof"] as? JsonPrimitive)?.content == "true"
                val bufferB64 = (body["buffer_b64"] as? JsonPrimitive)?.content ?: ""
                val decoded = if (bufferB64.isEmpty()) {
                    ByteArray(0)
                } else {
                    Base64.getMimeDecoder().decode(bufferB64)
                }
                val chunkRemotePath = (body["path"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                val session = activeDiskDownload.get() ?: run {
                    val target = resolveContainedTarget(downloadPath ?: chunkRemotePath ?: "vfs_download")
                    if (target == null) {
                        _error.value = "download filename rejected by containment guard"
                        pendingDownloadFuture.getAndSet(null)?.complete(null)
                        return true
                    }
                    val part = target.resolveSibling(".${target.fileName}.ec0vfs.part")
                    val created = DiskDownloadSession(target, part, maxDownloadBytes)
                    if (!activeDiskDownload.compareAndSet(null, created)) {
                        created.abort()
                        activeDiskDownload.get()!!
                    } else {
                        created
                    }
                }
                session.write(offset, decoded, eof)
                if (session.overflowed) {
                    _error.value = "vfs download exceeded the ${maxDownloadBytes}B safety cap — aborted"
                    pendingDownloadFuture.getAndSet(null)?.complete(null)
                    resetAssembler()
                    return true
                }
                if (session.isComplete()) {
                    activeDiskDownload.compareAndSet(session, null)
                    val landed = session.finalizeToTarget()
                    val waiter = pendingDownloadFuture.getAndSet(null)
                    val shouldReadIntoMemory = waiter != null || session.totalBytes <= 16L * 1024 * 1024
                    val bytes = if (shouldReadIntoMemory) {
                        runCatching { java.nio.file.Files.readAllBytes(landed) }.getOrDefault(ByteArray(0))
                    } else {
                        ByteArray(0)
                    }
                    _downloadBytes.value = landed.toString() to bytes
                    _lastDownloadedPath.value = landed.toString()
                    waiter?.complete(bytes)
                }
                true
            }
            VfsProtocol.INFO_VFS_ERROR -> {
                _error.value = (body["message"] as? JsonPrimitive)?.content ?: "VFS error"
                pendingDownloadFuture.getAndSet(null)?.complete(null)
                // Fail any currently waiting browse futures cleanly so WebDAV doesn't hang for 5s
                val keys = pendingBrowseByPath.keys.toList()
                for (k in keys) {
                    pendingBrowseByPath.remove(k)?.forEach { it.complete(null) }
                }
                true
            }
            else -> false
        }
    }

    /**
     * Canonical containment check (H2): the sanitized basename is resolved
     * against [destinationDir] with symlink-following canonicalization and must
     * land inside it — a `..`/absolute/hidden-path trick can never escape.
     * Returns null when the name is rejected.
     */
    private fun resolveContainedTarget(rawDownloadPath: String): java.nio.file.Path? {
        val safe = VfsPathGuard.safeDownloadFileName(rawDownloadPath) ?: return null
        val rootCanonical = destinationDir.toFile().canonicalFile
        val candidate = rootCanonical.resolve(safe).canonicalFile
        if (!ec0.core.engine.protocol.VfsPathGuard.isInsideRoot(
                canonicalRoot = rootCanonical.toString(),
                canonicalCandidate = candidate.toString(),
            )
        ) {
            return null
        }
        return candidate.toPath()
    }
}
