/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Pure-Kotlin, JVM-unit-testable coordinator for Ec0CompanionService lifecycle,
 * Wi-Fi multicast lock, Ktor receiver, discovery sweeps, and presence beacons.
 */
package ec0.android

import ec0.core.engine.EngineConnectionState
import ec0.core.engine.android.AndroidCompanionRuntime
import ec0.core.engine.android.PairingStepState
import ec0.core.engine.crypto.PinnedPeer
import ec0.ui.models.TransferItem
import ec0.ui.models.UiDevice
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Abstraction over Android's `WifiManager.MulticastLock` for JVM unit tests. */
interface MulticastLockHandle {
    val isHeld: Boolean
    fun acquire()
    fun release()
}

/** Abstraction over the Ktor LocalSend receiver lifecycle for [CompanionServiceHost]. */
interface CompanionReceiverHandle {
    val transferQueue: StateFlow<List<TransferItem>>
    fun start()
    fun stop()
}

class CompanionServiceHost(
    val runtime: AndroidCompanionRuntime,
    private val multicastLock: MulticastLockHandle,
    private val receiver: CompanionReceiverHandle,
    private val discoverSweep: suspend () -> List<UiDevice>,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryPeriodMs: Long = 5_000L,
    private val startMdnsOnServerStart: Boolean = true,
    private val beaconPeriodMs: Long = 15_000L,
    private val startAsyncOnIo: Boolean = false,
    private val onRuntimeStarted: () -> Unit = {},
) : Closeable {

    private val started = AtomicBoolean(false)
    private var startupJob: Job? = null
    private var discoveryTickerJob: Job? = null
    private var manualScanJob: Job? = null
    private var pairingJob: Job? = null
    private var presenceBeaconJob: Job? = null
    private var presenceBeaconConnectedJob: Job? = null

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _devices = MutableStateFlow<List<UiDevice>>(emptyList())
    val devices: StateFlow<List<UiDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    val receiverTransfers: StateFlow<List<TransferItem>>
        get() = receiver.transferQueue

    val pairingState: StateFlow<PairingStepState>
        get() = runtime.pairingState

    val pinnedPeers: StateFlow<List<PinnedPeer>> = runtime.node.pinnedPeers

    val trustedPeerCount: StateFlow<Int> = runtime.node.pinnedPeers
        .map { it.size }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = runtime.refreshPinnedPeers().size,
        )

    fun start() {
        if (!started.compareAndSet(false, true)) return
        _isRunning.value = true

        Ec0NotificationListener.attachRuntime(runtime)
        val bootNetworkStack: () -> Unit = {
            runCatching { multicastLock.acquire() }
            runCatching { runtime.start(startMdns = startMdnsOnServerStart) }
            runCatching { onRuntimeStarted() }
            runCatching { receiver.start() }
        }
        if (startAsyncOnIo) {
            startupJob = scope.launch(ioDispatcher) { bootNetworkStack() }
        } else {
            bootNetworkStack()
        }

        if (discoveryPeriodMs > 0L) {
            discoveryTickerJob = scope.launch(ioDispatcher) {
                while (isActive) {
                    runCatching { _devices.value = discoverSweep() }
                    delay(discoveryPeriodMs)
                }
            }
        }

        if (beaconPeriodMs > 0L) {
            presenceBeaconJob = scope.launch(ioDispatcher) {
                while (isActive) {
                    runCatching { runtime.onDeviceWakeOrNetworkValidated() }
                    delay(beaconPeriodMs)
                }
            }
            presenceBeaconConnectedJob = scope.launch(ioDispatcher) {
                runtime.node.connectionStates.collect { states ->
                    if (states.values.any { it == EngineConnectionState.CONNECTED }) {
                        runCatching { runtime.onDeviceWakeOrNetworkValidated() }
                    }
                }
            }
        }
    }

    fun startScan() {
        if (_scanning.value) return
        if (!multicastLock.isHeld) {
            runCatching { multicastLock.acquire() }
        }
        manualScanJob = scope.launch(ioDispatcher) {
            _scanning.value = true
            try {
                _devices.value = discoverSweep()
            } catch (_: Throwable) {
                // Keep existing devices list on transient socket errors
            } finally {
                _scanning.value = false
            }
        }
    }

    fun pairWithUriAsync(
        rawUri: String,
        onStep: (PairingStepState) -> Unit = {},
    ): Job {
        pairingJob?.cancel()
        val job = scope.launch(ioDispatcher) {
            runtime.pairWithDesktopUriDetailed(rawUri, onStep = onStep)
        }
        pairingJob = job
        return job
    }

    fun pairWithUriBlocking(
        rawUri: String,
        onStep: (PairingStepState) -> Unit = {},
    ): PairingStepState = runtime.pairWithDesktopUriDetailed(rawUri, onStep = onStep)

    fun resetPairingState() {
        runtime.resetPairingState()
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        _isRunning.value = false
        startupJob?.cancel()
        startupJob = null
        discoveryTickerJob?.cancel()
        discoveryTickerJob = null
        manualScanJob?.cancel()
        manualScanJob = null
        pairingJob?.cancel()
        pairingJob = null
        presenceBeaconJob?.cancel()
        presenceBeaconJob = null
        presenceBeaconConnectedJob?.cancel()
        presenceBeaconConnectedJob = null

        if (Ec0NotificationListener.currentRuntime() === runtime) {
            Ec0NotificationListener.attachRuntime(null)
        }
        runCatching { receiver.stop() }
        runCatching { multicastLock.release() }
        runCatching { runtime.close() }
    }

    override fun close() {
        stop()
    }
}
