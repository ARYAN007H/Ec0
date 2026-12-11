/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Chunked, Resumable File & Folder Transfer Service (`docs/engine/design.md` §6.2):
 *   - 256 KiB default chunk size with per-chunk SHA-256 + full-file SHA-256.
 *   - Persistent `.ec0part` + `.ec0part.meta` resume manifest on disk so interrupted
 *     transfers resume from the exact last verified chunk (`resume_from_chunk`).
 *   - Deterministic mid-stream cancellation (`cancelSignal` checked between every chunk)
 *     with `FINISHED_STATES` guard so `CANCELLED` never flips to `COMPLETED`.
 *   - Defense-in-depth path traversal validation (`sanitizeRelativePath` + canonical root check).
 */
package ec0.core.engine.services

import ec0.core.engine.Ec0Envelope
import ec0.core.engine.EngineConstants
import ec0.core.engine.EngineEncoding
import ec0.core.engine.EngineEncoding.toHex
import ec0.core.engine.protocol.FileAcceptCommand
import ec0.core.engine.protocol.FileCancelCommand
import ec0.core.engine.protocol.FileCompleteInfo
import ec0.core.engine.protocol.FileEntryManifest
import ec0.core.engine.protocol.FileOfferCommand
import ec0.core.engine.protocol.FileTransferProtocol
import ec0.core.engine.protocol.FileTransferState
import ec0.core.engine.transport.BulkDataPlaneClient
import ec0.core.engine.transport.BulkStreamFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class TransferProgressSnapshot(
    val transferId: String,
    val isOutgoing: Boolean,
    val state: FileTransferState,
    val totalBytes: Long,
    val transferredBytes: Long,
    val totalFiles: Int,
    val completedFiles: Int,
    val failureReason: String? = null,
    val displayName: String = "",
    val savedLocalPath: String? = null,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long? = null,
)

class FileTransferService(
    private val downloadDir: File,
    val defaultChunkSize: Int = EngineConstants.DEFAULT_FILE_CHUNK_BYTES,
    private val autoAcceptIncomingOffers: Boolean = true,
    private val beforeChunkHook: () -> Unit = {},
) {
    companion object {
        const val FAST_LAN_CHUNK_BYTES: Int = 1024 * 1024 // 1 MiB for low-RTT 5GHz Wi-Fi
        const val SOFTAP_CHUNK_BYTES: Int = 64 * 1024 // 64 KiB for SoftAP / high-jitter links

        /**
         * Walled-garden caps on incoming offers (audit M4): offers auto-accept
         * by design, so a compromised paired peer must not be able to exhaust
         * the state map or fill the disk without bound. Generous enough that
         * real folder sync is unaffected.
         */
        const val MAX_FILES_PER_INCOMING_OFFER: Int = 4_096
        const val MAX_TOTAL_BYTES_PER_INCOMING_OFFER: Long = 64L * 1024 * 1024 * 1024
        const val MAX_CONCURRENT_INCOMING_TRANSFERS: Int = 4

        /**
         * Selects an optimal file transfer chunk size (`64 KiB`, `256 KiB`, or `1 MiB`)
         * based on measured link RTT (`rttMs`) and whether the connection traverses a
         * mobile hotspot (`isSoftApLink`).
         */
        fun recommendChunkSize(rttMs: Long, isSoftApLink: Boolean = false): Int = when {
            isSoftApLink || rttMs > 40L -> SOFTAP_CHUNK_BYTES
            rttMs in 1L..4L -> FAST_LAN_CHUNK_BYTES
            else -> EngineConstants.DEFAULT_FILE_CHUNK_BYTES
        }
    }
    interface OutboundTransport {
        fun sendCmd(cmdType: String, cmdBody: JsonObject)
        fun sendInfo(infoType: String, infoBody: JsonObject)
        fun sendChunk(frame: BulkStreamFrame)

        /**
         * Optional dedicated encrypted TCP Bulk Data Plane receiver hook.
         * Returns `(port, tokenHex)` when supported so large file streams bypass
         * the WebSocket control plane completely.
         */
        fun negotiateBulkReceiver(transferId: String, onFrame: (BulkStreamFrame) -> Unit): Pair<Int, String>? = null

        /**
         * Optional dedicated encrypted TCP Bulk Data Plane sender dialer.
         * Returns a connected [BulkDataPlaneClient] or null to fall back to [sendChunk].
         */
        fun openBulkSender(transferId: String, bulkPort: Int, bulkToken: String): BulkDataPlaneClient? = null

        /**
         * Dispatches outgoing chunk streaming off the control receive loop so
         * heartbeats, remote input, clipboard, and `file_cancel` remain instantaneous.
         * Defaults to synchronous execution for deterministic unit tests.
         */
        fun runAsyncTransfer(task: () -> Unit) = task()
    }

    private data class OutgoingTransferContext(
        val offer: FileOfferCommand,
        val sourceFilesById: Map<String, File>,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val streamingActive: AtomicBoolean = AtomicBoolean(false),
        val receiverVerifiedFileIds: MutableSet<String> = java.util.Collections.synchronizedSet(linkedSetOf()),
    )

    private data class IncomingFileState(
        val transferId: String,
        val manifest: FileEntryManifest,
        val chunkSize: Int,
        val finalFile: File,
        val partFile: File,
        val metaFile: File,
        var nextChunkIndex: Int,
        var completed: Boolean = false,
        var openRaf: RandomAccessFile? = null,
        var chunksSinceMetaFlush: Int = 0,
    ) {
        fun closeHandle() {
            runCatching { openRaf?.close() }
            openRaf = null
        }
    }

    private data class IncomingTransferContext(
        val offer: FileOfferCommand,
        val filesById: Map<String, IncomingFileState>,
        val filesByStreamId: Map<Int, IncomingFileState>,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun closeAllHandles() {
            filesById.values.forEach { it.closeHandle() }
        }
    }

    private val stateLock = ReentrantLock()
    private val streamIdCounter = AtomicInteger(50_000)
    private val outgoingTransfers = ConcurrentHashMap<String, OutgoingTransferContext>()
    private val incomingTransfers = ConcurrentHashMap<String, IncomingTransferContext>()
    private val streamIdToTransferId = ConcurrentHashMap<Int, String>()

    private val _transfers = MutableStateFlow<Map<String, TransferProgressSnapshot>>(emptyMap())
    val transfers: StateFlow<Map<String, TransferProgressSnapshot>> = _transfers.asStateFlow()

    init {
        downloadDir.mkdirs()
    }

    /**
     * Recursively collects all regular files in [directory] (or a single file)
     * and sends a `file_offer` command.
     */
    fun createOfferFromDirectoryOrFile(
        rootFileOrDir: File,
        transferId: String = UUID.randomUUID().toString(),
        chunkSize: Int = defaultChunkSize,
    ): FileOfferCommand {
        require(rootFileOrDir.exists()) { "Source path does not exist: $rootFileOrDir" }
        val pairs = mutableListOf<Pair<File, String>>()
        if (rootFileOrDir.isFile) {
            pairs.add(rootFileOrDir to rootFileOrDir.name)
        } else {
            val baseDir = rootFileOrDir.parentFile ?: rootFileOrDir
            rootFileOrDir.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach { file ->
                    val rel = file.relativeTo(baseDir).invariantSeparatorsPath
                    pairs.add(file to FileTransferProtocol.sanitizeRelativePath(rel))
                }
        }
        return registerOutgoingOffer(
            filesWithRelativePaths = pairs,
            transferId = transferId,
            chunkSize = chunkSize,
        )
    }

    /**
     * Collects multiple files and/or directories into a single pipelined [FileOfferCommand]
     * so all selected files stream sequentially over one persistent Bulk Data Plane connection.
     */
    fun createOfferFromFiles(
        roots: List<File>,
        transferId: String = UUID.randomUUID().toString(),
        chunkSize: Int = defaultChunkSize,
    ): FileOfferCommand {
        require(roots.isNotEmpty()) { "Source list cannot be empty" }
        val pairs = mutableListOf<Pair<File, String>>()
        val usedRelPaths = HashSet<String>()
        for (root in roots) {
            if (!root.exists()) continue
            if (root.isFile) {
                var rel = FileTransferProtocol.sanitizeRelativePath(root.name)
                if (!usedRelPaths.add(rel)) {
                    val base = rel.substringBeforeLast('.', rel)
                    val ext = rel.substringAfterLast('.', "")
                    var suffix = 2
                    while (true) {
                        val candidate = if (ext.isNotEmpty() && rel.contains('.')) "${base}_$suffix.$ext" else "${base}_$suffix"
                        if (usedRelPaths.add(candidate)) {
                            rel = candidate
                            break
                        }
                        suffix++
                    }
                }
                pairs.add(root to rel)
            } else if (root.isDirectory) {
                val baseDir = root.parentFile ?: root
                root.walkTopDown()
                    .filter { it.isFile }
                    .sortedBy { it.invariantSeparatorsPath }
                    .forEach { file ->
                        val rel = FileTransferProtocol.sanitizeRelativePath(file.relativeTo(baseDir).invariantSeparatorsPath)
                        if (usedRelPaths.add(rel)) {
                            pairs.add(file to rel)
                        }
                    }
            }
        }
        return registerOutgoingOffer(
            filesWithRelativePaths = pairs,
            transferId = transferId,
            chunkSize = chunkSize,
        )
    }

    /**
     * Builds and registers an outgoing [FileOfferCommand] for [filesWithRelativePaths].
     */
    fun registerOutgoingOffer(
        filesWithRelativePaths: List<Pair<File, String>>,
        transferId: String = UUID.randomUUID().toString(),
        chunkSize: Int = defaultChunkSize,
    ): FileOfferCommand {
        require(filesWithRelativePaths.isNotEmpty()) { "Cannot create empty file offer" }
        val manifests = mutableListOf<FileEntryManifest>()
        val sourceMap = linkedMapOf<String, File>()

        filesWithRelativePaths.forEachIndexed { idx, (file, rawRelPath) ->
            require(file.isFile) { "Not a regular file: $file" }
            val cleanRelPath = FileTransferProtocol.sanitizeRelativePath(rawRelPath)
            val fileId = "f-$idx-${Sha256FileHasher.sha256Hex(cleanRelPath.encodeToByteArray()).take(12)}"
            val streamId = streamIdCounter.incrementAndGet()
            val shaHex = Sha256FileHasher.sha256Hex(file)
            val entry = FileEntryManifest(
                fileId = fileId,
                relativePath = cleanRelPath,
                sizeBytes = file.length(),
                sha256 = shaHex,
                lastModifiedMs = file.lastModified(),
                streamId = streamId,
            )
            manifests.add(entry)
            sourceMap[fileId] = file
        }

        val offer = FileOfferCommand(
            transferId = transferId,
            chunkSize = chunkSize,
            files = manifests,
        )
        outgoingTransfers[transferId] = OutgoingTransferContext(
            offer = offer,
            sourceFilesById = sourceMap,
        )
        updateSnapshot(
            TransferProgressSnapshot(
                transferId = transferId,
                isOutgoing = true,
                state = FileTransferState.OFFERED,
                totalBytes = offer.totalBytes,
                transferredBytes = 0L,
                totalFiles = offer.files.size,
                completedFiles = 0,
                displayName = offerDisplayName(offer),
            ),
        )
        return offer
    }

    /** Removes completed, failed, or cancelled transfers from the visible queue. */
    fun clearFinishedTransfers() {
        stateLock.withLock {
            val remaining = _transfers.value.filterValues { !it.state.isTerminal }
            if (remaining.size != _transfers.value.size) {
                _transfers.value = remaining
            }
        }
        evictTerminalIncomingTransfers()
    }

    private fun offerDisplayName(offer: FileOfferCommand): String {
        val first = offer.files.firstOrNull()?.relativePath?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() } ?: offer.transferId.take(8)
        return if (offer.files.size <= 1) first else "$first (+${offer.files.size - 1} more)"
    }

    /**
     * Sends the registered `file_offer` over [transport].
     */
    fun sendOffer(offer: FileOfferCommand, transport: OutboundTransport) {
        transport.sendCmd(FileTransferProtocol.CMD_FILE_OFFER, offer.toJsonObject())
    }

    /**
     * Re-offers any non-terminal, non-cancelled outgoing transfers over a newly
     * reconnected [transport] so the receiver replies with `resume_from_chunk`
     * from its `.ec0part.meta` resume manifest.
     */
    fun reofferInterruptedOutgoingTransfers(transport: OutboundTransport): Int {
        val pendingOffers = stateLock.withLock {
            outgoingTransfers.entries.mapNotNull { (id, ctx) ->
                val snap = _transfers.value[id]
                if (snap != null && !snap.state.isTerminal && !ctx.cancelled.get()) {
                    ctx.offer
                } else {
                    null
                }
            }
        }
        var sent = 0
        for (offer in pendingOffers) {
            runCatching {
                sendOffer(offer, transport)
                sent++
            }
        }
        return sent
    }

    /**
     * Cancels an active outgoing or incoming transfer immediately.
     * Enforces `FINISHED_STATES` so a completed transfer cannot be cancelled,
     * and a cancelled transfer can never later flip to `COMPLETED`.
     */
    fun cancelTransfer(
        transferId: String,
        reason: String = "cancelled_by_user",
        transport: OutboundTransport? = null,
    ): Boolean {
        val transitioned = stateLock.withLock {
            val current = _transfers.value[transferId] ?: return@withLock false
            if (current.state.isTerminal) return@withLock false
            outgoingTransfers[transferId]?.cancelled?.set(true)
            incomingTransfers[transferId]?.let { inc ->
                inc.cancelled.set(true)
                inc.closeAllHandles()
                if (reason == "cancelled_by_user" || reason == "declined_by_peer") {
                    inc.filesById.values.forEach { f ->
                        if (!f.completed) {
                            runCatching { f.partFile.delete() }
                            runCatching { f.metaFile.delete() }
                        }
                    }
                }
            }
            updateSnapshotLocked(
                current.copy(
                    state = FileTransferState.CANCELLED,
                    failureReason = reason,
                ),
            )
            true
        }
        if (transitioned && transport != null) {
            val cancelCmd = FileCancelCommand(transferId = transferId, reason = reason)
            transport.sendCmd(FileTransferProtocol.CMD_FILE_CANCEL, cancelCmd.toJsonObject())
        }
        return transitioned
    }

    /**
     * Handles an incoming control envelope (`file_offer`, `file_accept`, `file_cancel`, `file_complete`).
     * Returns `true` if handled by this service.
     */
    fun handleControlEnvelope(
        envelope: Ec0Envelope,
        transport: OutboundTransport,
        maxChunksToSendForTest: Int = Int.MAX_VALUE,
        onChunkSentHook: (transferId: String, chunksSentSoFar: Int) -> Unit = { _, _ -> },
    ): Boolean {
        val type = envelope.bodyType ?: return false
        val body = envelope.innerBodyObject ?: return false

        return when (type) {
            FileTransferProtocol.CMD_FILE_OFFER -> {
                val offer = FileOfferCommand.fromJsonObject(body)
                handleIncomingOffer(offer, transport)
                true
            }
            FileTransferProtocol.CMD_FILE_ACCEPT -> {
                val accept = FileAcceptCommand.fromJsonObject(body)
                handleIncomingAccept(accept, transport, maxChunksToSendForTest, onChunkSentHook)
                true
            }
            FileTransferProtocol.CMD_FILE_CANCEL -> {
                val cancel = FileCancelCommand.fromJsonObject(body)
                handleIncomingCancel(cancel)
                true
            }
            FileTransferProtocol.INFO_FILE_COMPLETE -> {
                val complete = FileCompleteInfo.fromJsonObject(body)
                handleIncomingFileComplete(complete)
                true
            }
            else -> false
        }
    }

    private fun handleIncomingOffer(offer: FileOfferCommand, transport: OutboundTransport) {
        evictTerminalIncomingTransfers()
        // Walled-garden caps (audit M4): reject oversize offers honestly BEFORE
        // registering state or writing any part/resume files.
        if (offer.files.size > MAX_FILES_PER_INCOMING_OFFER ||
            offer.totalBytes > MAX_TOTAL_BYTES_PER_INCOMING_OFFER ||
            incomingTransfers.size >= MAX_CONCURRENT_INCOMING_TRANSFERS
        ) {
            failIncomingOfferAtGate(
                offer,
                reason = when {
                    offer.files.size > MAX_FILES_PER_INCOMING_OFFER ->
                        "offer exceeds ${MAX_FILES_PER_INCOMING_OFFER} files per incoming transfer"
                    offer.totalBytes > MAX_TOTAL_BYTES_PER_INCOMING_OFFER ->
                        "offer exceeds ${MAX_TOTAL_BYTES_PER_INCOMING_OFFER} total bytes per incoming transfer"
                    else -> "too many concurrent incoming transfers (max $MAX_CONCURRENT_INCOMING_TRANSFERS)"
                },
            )
            return
        }
        val filesById = linkedMapOf<String, IncomingFileState>()
        val filesByStreamId = linkedMapOf<Int, IncomingFileState>()
        val resumeMap = linkedMapOf<String, Int>()
        var alreadyReceivedBytes = 0L

        for (manifest in offer.files) {
            val finalFile = resolveSafeTargetFile(manifest.relativePath)
            finalFile.parentFile?.mkdirs()
            val partFile = File(finalFile.parentFile, "${finalFile.name}.ec0part")
            val metaFile = File(finalFile.parentFile, "${finalFile.name}.ec0part.meta")

            val resumeChunk = inspectResumePosition(
                transferId = offer.transferId,
                manifest = manifest,
                chunkSize = offer.chunkSize,
                partFile = partFile,
                metaFile = metaFile,
            )
            resumeMap[manifest.fileId] = resumeChunk
            alreadyReceivedBytes += minOf(manifest.sizeBytes, resumeChunk.toLong() * offer.chunkSize.toLong())

            val fileState = IncomingFileState(
                transferId = offer.transferId,
                manifest = manifest,
                chunkSize = offer.chunkSize,
                finalFile = finalFile,
                partFile = partFile,
                metaFile = metaFile,
                nextChunkIndex = resumeChunk,
            )
            filesById[manifest.fileId] = fileState
            filesByStreamId[manifest.streamId] = fileState
            streamIdToTransferId[manifest.streamId] = offer.transferId
        }

        incomingTransfers[offer.transferId] = IncomingTransferContext(
            offer = offer,
            filesById = filesById,
            filesByStreamId = filesByStreamId,
        )

        updateSnapshot(
            TransferProgressSnapshot(
                transferId = offer.transferId,
                isOutgoing = false,
                state = if (autoAcceptIncomingOffers) FileTransferState.TRANSFERRING else FileTransferState.OFFERED,
                totalBytes = offer.totalBytes,
                transferredBytes = alreadyReceivedBytes,
                totalFiles = offer.files.size,
                completedFiles = 0,
                displayName = offerDisplayName(offer),
            ),
        )

        if (autoAcceptIncomingOffers) {
            val bulkTicket = runCatching {
                transport.negotiateBulkReceiver(offer.transferId) { bulkFrame ->
                    handleBulkChunk(bulkFrame, transport)
                }
            }.getOrNull()
            val acceptCmd = FileAcceptCommand(
                transferId = offer.transferId,
                accepted = true,
                resumeFromChunk = resumeMap,
                bulkPort = bulkTicket?.first,
                bulkToken = bulkTicket?.second,
            )
            transport.sendCmd(FileTransferProtocol.CMD_FILE_ACCEPT, acceptCmd.toJsonObject())
        }
    }

    /**
     * Streams chunks for an accepted outgoing transfer, starting each file from
     * `accept.resumeFromChunk[fileId] ?: 0` and polling `cancelled` before every chunk.
     */
    private fun handleIncomingAccept(
        accept: FileAcceptCommand,
        transport: OutboundTransport,
        maxChunksToSendForTest: Int,
        onChunkSentHook: (transferId: String, chunksSentSoFar: Int) -> Unit,
    ) {
        val ctx = outgoingTransfers[accept.transferId] ?: return
        if (!accept.accepted) {
            stateLock.withLock {
                val cur = _transfers.value[accept.transferId] ?: return
                if (!cur.state.isTerminal) {
                    updateSnapshotLocked(
                        cur.copy(
                            state = FileTransferState.FAILED,
                            failureReason = accept.reason.ifBlank { "declined_by_peer" },
                        ),
                    )
                }
            }
            return
        }

        val Offer = ctx.offer
        var bytesTransferred = 0L
        for (manifest in Offer.files) {
            val totalChunks = manifest.totalChunks(Offer.chunkSize)
            val startChunk = (accept.resumeFromChunk[manifest.fileId] ?: 0).coerceAtLeast(0)
            if (manifest.sizeBytes > 0L && startChunk >= totalChunks) {
                ctx.receiverVerifiedFileIds.add(manifest.fileId)
            }
            bytesTransferred += minOf(manifest.sizeBytes, startChunk.toLong() * Offer.chunkSize.toLong())
        }

        stateLock.withLock {
            val cur = _transfers.value[accept.transferId] ?: return
            if (cur.state.isTerminal) return
            updateSnapshotLocked(
                cur.copy(
                    state = FileTransferState.TRANSFERRING,
                    transferredBytes = bytesTransferred,
                ),
            )
        }

        if (!ctx.streamingActive.compareAndSet(false, true)) {
            return // Already streaming this transfer on a worker thread
        }

        val runner: () -> Unit = runner@{
            var bulkClient: BulkDataPlaneClient? = null
            try {
                if (accept.bulkPort != null && !accept.bulkToken.isNullOrBlank()) {
                    bulkClient = runCatching {
                        transport.openBulkSender(accept.transferId, accept.bulkPort, accept.bulkToken)
                    }.getOrNull()
                }
                val emitFrame: (BulkStreamFrame) -> Unit = { frame ->
                    val bc = bulkClient
                    if (bc != null) {
                        bc.sendFrame(frame)
                    } else {
                        transport.sendChunk(frame)
                    }
                }

                var chunksSentInSession = 0
                var filesCompleted = 0

                for (manifest in Offer.files) {
                    if (ctx.cancelled.get() || isTerminalState(accept.transferId)) return@runner
                    val srcFile = ctx.sourceFilesById[manifest.fileId] ?: continue
                    val totalChunks = manifest.totalChunks(Offer.chunkSize)
                    val startChunk = (accept.resumeFromChunk[manifest.fileId] ?: 0).coerceIn(0, totalChunks)

                    if (manifest.sizeBytes == 0L) {
                        if (chunksSentInSession >= maxChunksToSendForTest) return@runner
                        emitFrame(
                            BulkStreamFrame(
                                streamId = manifest.streamId,
                                chunkIndex = 0,
                                flags = BulkStreamFrame.FLAG_FINAL_CHUNK,
                                sha256 = Sha256FileHasher.sha256Bytes(ByteArray(0)),
                                payload = ByteArray(0),
                            ),
                        )
                        chunksSentInSession++
                        filesCompleted++
                        onChunkSentHook(accept.transferId, chunksSentInSession)
                        continue
                    }

                    RandomAccessFile(srcFile, "r").use { raf ->
                        for (chunkIdx in startChunk until totalChunks) {
                            if (ctx.cancelled.get() || isTerminalState(accept.transferId)) {
                                runCatching {
                                    emitFrame(
                                        BulkStreamFrame(
                                            streamId = manifest.streamId,
                                            chunkIndex = chunkIdx,
                                            flags = BulkStreamFrame.FLAG_STREAM_ABORT,
                                            sha256 = ByteArray(32),
                                            payload = ByteArray(0),
                                        ),
                                    )
                                }
                                return@runner
                            }
                            if (chunksSentInSession >= maxChunksToSendForTest) {
                                return@runner // Simulated connection drop for resume testing
                            }

                            val offset = chunkIdx.toLong() * Offer.chunkSize.toLong()
                            val remaining = (manifest.sizeBytes - offset).toInt()
                            val readLen = minOf(Offer.chunkSize, remaining)
                            val buf = ByteArray(readLen)
                            raf.seek(offset)
                            raf.readFully(buf)

                            val isFinal = chunkIdx == totalChunks - 1
                            val flags = if (isFinal) BulkStreamFrame.FLAG_FINAL_CHUNK else BulkStreamFrame.FLAG_DATA
                            beforeChunkHook()
                            emitFrame(
                                BulkStreamFrame(
                                    streamId = manifest.streamId,
                                    chunkIndex = chunkIdx,
                                    flags = flags,
                                    sha256 = Sha256FileHasher.sha256Bytes(buf),
                                    payload = buf,
                                ),
                            )
                            bytesTransferred += buf.size.toLong()
                            chunksSentInSession++
                            if (isFinal) filesCompleted++

                            stateLock.withLock {
                                val cur = _transfers.value[accept.transferId]
                                if (cur != null && !cur.state.isTerminal) {
                                    updateSnapshotLocked(
                                        cur.copy(
                                            transferredBytes = bytesTransferred,
                                            completedFiles = filesCompleted,
                                        ),
                                    )
                                }
                            }

                            onChunkSentHook(accept.transferId, chunksSentInSession)
                        }
                    }
                }
                bulkClient?.finishCleanly()
            } finally {
                runCatching { bulkClient?.close() }
                ctx.streamingActive.set(false)
            }
        }
        transport.runAsyncTransfer(runner)
    }

    /**
     * Processes an incoming binary [BulkStreamFrame] for an active file transfer.
     * Verifies per-chunk SHA-256, writes at exact offset in `.ec0part`, updates `.ec0part.meta`,
     * and on `FLAG_FINAL_CHUNK` verifies the full-file SHA-256 before atomic rename to final destination.
     */
    fun handleBulkChunk(frame: BulkStreamFrame, transport: OutboundTransport): Boolean {
        val transferId = streamIdToTransferId[frame.streamId] ?: return false
        val ctx = incomingTransfers[transferId] ?: return false
        if (ctx.cancelled.get() || isTerminalState(transferId)) {
            return true
        }

        val fileState = ctx.filesByStreamId[frame.streamId] ?: return false
        if (frame.flags == BulkStreamFrame.FLAG_STREAM_ABORT) {
            cancelTransfer(transferId, reason = "peer_stream_abort", transport = null)
            return true
        }

        if (frame.chunkIndex != fileState.nextChunkIndex) {
            failTransfer(
                transferId,
                "Out-of-order file chunk for ${fileState.manifest.relativePath}: expected ${fileState.nextChunkIndex}, got ${frame.chunkIndex}",
            )
            return true
        }

        val actualChunkSha = Sha256FileHasher.sha256Bytes(frame.payload)
        if (!EngineEncoding.constantTimeEquals(actualChunkSha, frame.sha256)) {
            failTransfer(
                transferId,
                "Per-chunk SHA-256 mismatch on ${fileState.manifest.relativePath} chunk ${frame.chunkIndex}",
            )
            return true
        }

        val offset = frame.chunkIndex.toLong() * fileState.chunkSize.toLong()
        if (offset + frame.payload.size.toLong() > fileState.manifest.sizeBytes) {
            failTransfer(
                transferId,
                "Chunk ${frame.chunkIndex} exceeds declared file size ${fileState.manifest.sizeBytes}",
            )
            return true
        }

        synchronized(fileState) {
            val raf = fileState.openRaf ?: RandomAccessFile(fileState.partFile, "rw").also { fileState.openRaf = it }
            raf.seek(offset)
            if (frame.payload.isNotEmpty()) {
                raf.write(frame.payload)
            }

            fileState.nextChunkIndex = frame.chunkIndex + 1
            val isFinal = (frame.flags and BulkStreamFrame.FLAG_FINAL_CHUNK) != 0
            writeResumeMeta(
                metaFile = fileState.metaFile,
                transferId = transferId,
                manifest = fileState.manifest,
                chunkSize = fileState.chunkSize,
                nextContiguousChunk = fileState.nextChunkIndex,
            )

            if (isFinal) {
                fileState.closeHandle()
                val wholeFileShaHex = Sha256FileHasher.sha256Hex(fileState.partFile)
                if (!EngineEncoding.constantTimeEquals(
                        wholeFileShaHex.encodeToByteArray(),
                        fileState.manifest.sha256.lowercase().encodeToByteArray(),
                    )
                ) {
                    failTransfer(
                        transferId,
                        "Full-file SHA-256 mismatch for ${fileState.manifest.relativePath}: expected ${fileState.manifest.sha256}, got $wholeFileShaHex",
                    )
                    return true
                }

                // Atomic rename .ec0part -> finalFile and clean up .ec0part.meta
                Files.move(
                    fileState.partFile.toPath(),
                    fileState.finalFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                if (fileState.manifest.lastModifiedMs > 0L) {
                    fileState.finalFile.setLastModified(fileState.manifest.lastModifiedMs)
                }
                fileState.metaFile.delete()
                fileState.completed = true

                val completeInfo = FileCompleteInfo(
                    transferId = transferId,
                    fileId = fileState.manifest.fileId,
                    sha256 = wholeFileShaHex,
                )
                transport.sendInfo(FileTransferProtocol.INFO_FILE_COMPLETE, completeInfo.toJsonObject())
            }
        }

        stateLock.withLock {
            val cur = _transfers.value[transferId]
            if (cur != null && !cur.state.isTerminal) {
                val doneCount = ctx.filesById.values.count { it.completed }
                val allDone = doneCount == ctx.filesById.size
                val savedPath = if (allDone) {
                    if (ctx.filesById.size == 1) {
                        fileState.finalFile.canonicalPath
                    } else {
                        downloadDir.canonicalPath
                    }
                } else {
                    cur.savedLocalPath
                }
                updateSnapshotLocked(
                    cur.copy(
                        state = if (allDone) FileTransferState.COMPLETED else FileTransferState.TRANSFERRING,
                        transferredBytes = (cur.transferredBytes + frame.payload.size.toLong()).coerceAtMost(cur.totalBytes),
                        completedFiles = doneCount,
                        savedLocalPath = savedPath,
                    ),
                )
            }
        }
        return true
    }

    /** Records a FAILED snapshot for an offer rejected at the cap gate (no accept sent). */
    private fun failIncomingOfferAtGate(offer: FileOfferCommand, reason: String) {
        updateSnapshot(
            TransferProgressSnapshot(
                transferId = offer.transferId,
                isOutgoing = false,
                state = FileTransferState.FAILED,
                totalBytes = offer.totalBytes,
                transferredBytes = 0L,
                totalFiles = offer.files.size,
                completedFiles = 0,
                failureReason = reason,
                displayName = offerDisplayName(offer),
            ),
        )
    }

    /**
     * Drops finished incoming contexts (terminal snapshots) so the concurrency
     * cap measures ACTIVE transfers and the stream-id routing map cannot grow
     * without bound across a long-running session.
     */
    private fun evictTerminalIncomingTransfers() {
        val terminalIds = incomingTransfers.keys.filter { id ->
            _transfers.value[id]?.state?.isTerminal == true
        }
        for (id in terminalIds) {
            val ctx = incomingTransfers.remove(id) ?: continue
            for (streamId in ctx.filesByStreamId.keys) {
                streamIdToTransferId.remove(streamId)
            }
        }
    }

    private fun handleIncomingCancel(cancel: FileCancelCommand) {
        cancelTransfer(cancel.transferId, reason = cancel.reason, transport = null)
    }

    private fun handleIncomingFileComplete(complete: FileCompleteInfo) {
        val ctx = outgoingTransfers[complete.transferId] ?: return
        val manifest = ctx.offer.files.firstOrNull { it.fileId == complete.fileId } ?: return
        if (!manifest.sha256.equals(complete.sha256, ignoreCase = true)) {
            failTransfer(complete.transferId, "Receiver reported mismatched SHA-256 for ${manifest.relativePath}")
            return
        }
        ctx.receiverVerifiedFileIds.add(manifest.fileId)
        stateLock.withLock {
            val cur = _transfers.value[complete.transferId] ?: return
            if (cur.state.isTerminal) return
            val allComplete = ctx.receiverVerifiedFileIds.size >= ctx.offer.files.size
            if (allComplete) {
                updateSnapshotLocked(
                    cur.copy(
                        state = FileTransferState.COMPLETED,
                        completedFiles = ctx.receiverVerifiedFileIds.size,
                    ),
                )
            }
        }
    }

    private fun failTransfer(transferId: String, reason: String) {
        stateLock.withLock {
            val cur = _transfers.value[transferId] ?: return
            if (cur.state.isTerminal) return
            outgoingTransfers[transferId]?.cancelled?.set(true)
            incomingTransfers[transferId]?.let { inc ->
                inc.cancelled.set(true)
                inc.closeAllHandles()
            }
            updateSnapshotLocked(
                cur.copy(
                    state = FileTransferState.FAILED,
                    failureReason = reason,
                ),
            )
        }
    }

    private fun isTerminalState(transferId: String): Boolean = stateLock.withLock {
        _transfers.value[transferId]?.state?.isTerminal == true
    }

    private fun resolveSafeTargetFile(relativePath: String): File {
        val cleanRel = FileTransferProtocol.sanitizeRelativePath(relativePath)
        val rootCanonical = downloadDir.canonicalFile
        val candidate = File(rootCanonical, cleanRel).canonicalFile
        val rootPrefix = rootCanonical.path + File.separator
        if (!candidate.path.startsWith(rootPrefix)) {
            throw SecurityException("Path traversal blocked outside downloadDir: $cleanRel")
        }
        return candidate
    }

    private fun inspectResumePosition(
        transferId: String,
        manifest: FileEntryManifest,
        chunkSize: Int,
        partFile: File,
        metaFile: File,
    ): Int {
        if (!partFile.isFile || !metaFile.isFile) return 0
        val lines = runCatching { metaFile.readLines() }.getOrNull() ?: return 0
        val props = lines.mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq > 0) line.substring(0, eq) to line.substring(eq + 1) else null
        }.toMap()

        if (props["transfer_id"] != transferId) return 0
        if (props["file_id"] != manifest.fileId) return 0
        if (props["size_bytes"]?.toLongOrNull() != manifest.sizeBytes) return 0
        if (!props["sha256"].equals(manifest.sha256, ignoreCase = true)) return 0
        if (props["chunk_size"]?.toIntOrNull() != chunkSize) return 0

        val recordedChunk = props["next_chunk"]?.toIntOrNull() ?: return 0
        if (recordedChunk <= 0) return 0
        val requiredBytes = minOf(manifest.sizeBytes, recordedChunk.toLong() * chunkSize.toLong())
        return if (partFile.length() >= requiredBytes) recordedChunk else 0
    }

    private fun writeResumeMeta(
        metaFile: File,
        transferId: String,
        manifest: FileEntryManifest,
        chunkSize: Int,
        nextContiguousChunk: Int,
    ) {
        val text = buildString {
            append("transfer_id=").append(transferId).append('\n')
            append("file_id=").append(manifest.fileId).append('\n')
            append("size_bytes=").append(manifest.sizeBytes).append('\n')
            append("sha256=").append(manifest.sha256).append('\n')
            append("chunk_size=").append(chunkSize).append('\n')
            append("next_chunk=").append(nextContiguousChunk).append('\n')
        }
        metaFile.writeText(text)
    }

    private fun updateSnapshot(snapshot: TransferProgressSnapshot) {
        stateLock.withLock {
            updateSnapshotLocked(snapshot)
        }
    }

    private val speedTracker = TransferThroughputTracker()

    private fun updateSnapshotLocked(snapshot: TransferProgressSnapshot) {
        val enriched = when {
            snapshot.state == FileTransferState.TRANSFERRING -> {
                val sample = speedTracker.recordProgress(
                    transferId = snapshot.transferId,
                    transferredBytes = snapshot.transferredBytes,
                    totalBytes = snapshot.totalBytes,
                )
                snapshot.copy(
                    speedBytesPerSec = sample.bytesPerSecond.toLong(),
                    etaSeconds = sample.etaSeconds,
                )
            }
            snapshot.state.isTerminal -> {
                speedTracker.remove(snapshot.transferId)
                snapshot.copy(speedBytesPerSec = 0L, etaSeconds = 0L)
            }
            else -> snapshot
        }
        val next = LinkedHashMap(_transfers.value)
        next[enriched.transferId] = enriched
        _transfers.value = next
    }
}

internal object Sha256FileHasher {
    fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = sha256Bytes(bytes).toHex()

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().toHex()
    }
}
