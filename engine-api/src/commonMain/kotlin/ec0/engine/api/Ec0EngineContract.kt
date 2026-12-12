/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Swappable Backend Engine Contract (`ec0.engine.api`).
 *
 * Strict architectural boundary:
 *   - `:ui` (pure frontend) and platform shells depend ONLY on this contract + UI models.
 *   - `:core` (current Hybrid Rust JNI + Kotlin transport) and future 100% pure-Rust
 *     (`ec0-engine` FFI/IPC) or custom backends implement [Ec0EngineContract].
 *   - Swapping the engine requires ZERO edits to `:ui`, Android Compose screens,
 *     Desktop Compose views, or `ec0-mcp`.
 */
package ec0.engine.api

import kotlinx.coroutines.flow.StateFlow

enum class EngineBackendKind(val displayName: String) {
    RUST_NATIVE("Pure Rust Native Engine"),
    HYBRID_RUST_KOTLIN("Rust Crypto JNI + Kotlin Core"),
    KOTLIN_JVM("Kotlin Pure Fallback"),
    CUSTOM("Custom Engine Provider"),
}

data class EngineBackendDescriptor(
    val id: String,
    val kind: EngineBackendKind,
    val version: String,
    val cipherSuite: String,
    val nativeCryptoLoaded: Boolean,
    val supportsZeroRttResume: Boolean = true,
    val supportsHeadlessDaemon: Boolean = true,
)

data class EnginePeerSnapshot(
    val deviceId: String,
    val alias: String,
    val connected: Boolean,
    val transportLabel: String = "LAN",
    val postQuantumActive: Boolean = false,
    val batteryPct: Int? = null,
    val isCharging: Boolean = false,
)

data class EngineTransferSnapshot(
    val transferId: String,
    val peerDeviceId: String,
    val fileName: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val incoming: Boolean,
    val status: String,
)

data class EngineClipboardSnapshot(
    val text: String,
    val sourceAlias: String,
    val timestampMs: Long,
    val sensitive: Boolean = false,
)

data class EngineFocusSnapshot(
    val mode: String,
    val dndEnabled: Boolean,
)

/**
 * Pluggable continuity backend contract.
 * Any backend implementation (pure Rust FFI/daemon, current hybrid `:core`, or a
 * third-party transport engine) implements this minimal surface so UI and platform
 * shells remain 100% decoupled from engine internals.
 */
interface Ec0EngineContract {
    val backend: EngineBackendDescriptor
    val peers: StateFlow<List<EnginePeerSnapshot>>
    val transfers: StateFlow<List<EngineTransferSnapshot>>
    val latestClipboard: StateFlow<EngineClipboardSnapshot?>
    val focusState: StateFlow<EngineFocusSnapshot>

    fun start()
    fun stop()
    fun pairWithUri(rawUri: String): Result<String>
    fun unpairPeer(deviceId: String): Boolean
    fun pushClipboard(text: String, sensitive: Boolean = false): Boolean
    fun setFocusMode(mode: String): Boolean
    fun sendHandoffUrl(url: String): Boolean
    fun ringPeer(deviceId: String): Boolean
}

/** Factory SPI for registering and resolving swappable engine implementations. */
interface Ec0EngineProvider {
    val id: String
    val priority: Int
    fun isAvailable(): Boolean
    fun descriptor(): EngineBackendDescriptor
}

/**
 * Lightweight runtime registry of available backend engines.
 * Allows developers to plug in a pure-Rust engine provider (highest priority) or
 * a custom engine without modifying any UI or app module.
 */
object Ec0EngineRegistry {
    private val providers = mutableListOf<Ec0EngineProvider>()

    fun register(provider: Ec0EngineProvider) {
        providers.removeAll { it.id == provider.id }
        providers.add(provider)
    }

    fun availableProviders(): List<Ec0EngineProvider> =
        providers.filter { it.isAvailable() }.sortedByDescending { it.priority }

    fun activeDescriptor(): EngineBackendDescriptor? =
        availableProviders().firstOrNull()?.descriptor()

    fun clearForTest() {
        providers.clear()
    }
}
