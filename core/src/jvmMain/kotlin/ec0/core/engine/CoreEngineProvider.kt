/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Concrete [Ec0EngineProvider] & [Ec0EngineContract] adapter backed by `:core`
 * (Rust JNI crypto via `libec0_core.so` + Kotlin transport orchestrator).
 *
 * Developers who want to swap the backend to a 100% pure-Rust engine (`ec0-engine`)
 * or a custom transport only need to register a higher-priority [Ec0EngineProvider]
 * in [Ec0EngineRegistry] — zero changes needed in `:ui`, `:android-app`, `:desktop` UI,
 * or `ec0-mcp`.
 */
package ec0.core.engine

import ec0.core.engine.nativebridge.RustCoreBridge
import ec0.engine.api.Ec0EngineContract
import ec0.engine.api.Ec0EngineProvider
import ec0.engine.api.Ec0EngineRegistry
import ec0.engine.api.EngineBackendDescriptor
import ec0.engine.api.EngineBackendKind
import ec0.engine.api.EngineClipboardSnapshot
import ec0.engine.api.EngineFocusSnapshot
import ec0.engine.api.EnginePeerSnapshot
import ec0.engine.api.EngineTransferSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CoreHybridEngineProvider : Ec0EngineProvider {
    override val id: String = "ec0-hybrid-rust-kotlin"
    override val priority: Int = 50

    override fun isAvailable(): Boolean = true

    override fun descriptor(): EngineBackendDescriptor {
        val rustLoaded = RustCoreBridge.isNativeAvailable
        return EngineBackendDescriptor(
            id = id,
            kind = if (rustLoaded) EngineBackendKind.HYBRID_RUST_KOTLIN else EngineBackendKind.KOTLIN_JVM,
            version = "1.0.0",
            cipherSuite = "ML-KEM-768 + X25519 + Ed25519 · ChaCha20-Poly1305",
            nativeCryptoLoaded = rustLoaded,
            supportsZeroRttResume = true,
            supportsHeadlessDaemon = true,
        )
    }

    fun registerDefault() {
        Ec0EngineRegistry.register(this)
    }
}

/**
 * Wraps an [Ec0EngineNode] behind the pure swappable [Ec0EngineContract] interface.
 */
class CoreEngineContractAdapter(
    private val node: Ec0EngineNode,
) : Ec0EngineContract {
    override val backend: EngineBackendDescriptor
        get() = CoreHybridEngineProvider.descriptor()

    private val _peers = MutableStateFlow<List<EnginePeerSnapshot>>(emptyList())
    override val peers: StateFlow<List<EnginePeerSnapshot>> = _peers.asStateFlow()

    private val _transfers = MutableStateFlow<List<EngineTransferSnapshot>>(emptyList())
    override val transfers: StateFlow<List<EngineTransferSnapshot>> = _transfers.asStateFlow()

    private val _latestClipboard = MutableStateFlow<EngineClipboardSnapshot?>(null)
    override val latestClipboard: StateFlow<EngineClipboardSnapshot?> = _latestClipboard.asStateFlow()

    private val _focusState = MutableStateFlow(EngineFocusSnapshot(mode = "off", dndEnabled = false))
    override val focusState: StateFlow<EngineFocusSnapshot> = _focusState.asStateFlow()

    init {
        CoreHybridEngineProvider.registerDefault()
        refreshPeers()
    }

    fun refreshPeers() {
        val states = node.connectionStates.value
        _peers.value = node.pinnedPeers.value.map { peer ->
            val connected = states[peer.deviceId] == EngineConnectionState.CONNECTED
            EnginePeerSnapshot(
                deviceId = peer.deviceId,
                alias = peer.alias,
                connected = connected,
                transportLabel = if (connected) "Encrypted LAN" else "Offline",
                postQuantumActive = connected,
            )
        }
    }

    override fun start() {
        node.startServer(startMdns = true)
        refreshPeers()
    }

    override fun stop() {
        node.close()
        refreshPeers()
    }

    override fun pairWithUri(rawUri: String): Result<String> = runCatching {
        val payload = node.pairingCoordinator.acceptScannedQrUri(rawUri)
        node.pairAndConnectWithQrUri(rawUri)
        refreshPeers()
        payload.alias
    }

    override fun unpairPeer(deviceId: String): Boolean {
        val removed = node.pairingCoordinator.pinStore.unpair(deviceId)
        node.refreshPinnedPeers()
        refreshPeers()
        return removed
    }

    override fun pushClipboard(text: String, sensitive: Boolean): Boolean {
        if (sensitive) return false
        val peer = node.pinnedPeers.value.firstOrNull {
            node.connectionStates.value[it.deviceId] == EngineConnectionState.CONNECTED
        } ?: return false
        _latestClipboard.value = EngineClipboardSnapshot(
            text = text,
            sourceAlias = node.displayName,
            timestampMs = System.currentTimeMillis(),
            sensitive = false,
        )
        node.sendOrQueueClipboard(
            peerDeviceId = peer.deviceId,
            item = ec0.core.engine.protocol.ClipboardItem.text(
                text = text,
                isSensitive = false,
            ),
        )
        return true
    }

    override fun setFocusMode(mode: String): Boolean {
        val normalized = mode.lowercase()
        if (normalized !in setOf("off", "dnd", "work", "meeting")) return false
        _focusState.value = EngineFocusSnapshot(mode = normalized, dndEnabled = normalized != "off")
        runCatching { node.broadcastFocusModeToAll(mode = normalized, source = "engine_api") }
        return true
    }

    override fun sendHandoffUrl(url: String): Boolean {
        val peer = node.pinnedPeers.value.firstOrNull {
            node.connectionStates.value[it.deviceId] == EngineConnectionState.CONNECTED
        } ?: return false
        val session = node.activeSessionFor(peer.deviceId) ?: return false
        node.handoffAndProximityService.sendHandoffOpen(
            url = url,
            title = "Handoff Link",
            session = session,
        )
        return true
    }

    override fun ringPeer(deviceId: String): Boolean {
        val session = node.activeSessionFor(deviceId) ?: return false
        node.handoffAndProximityService.triggerFindMyPhoneRing(
            start = true,
            durationSeconds = 15,
            session = session,
        )
        return true
    }
}
