/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.localsend.client

import ec0.ui.models.DeviceSource
import ec0.ui.models.SettingsState
import ec0.ui.models.UiDevice
import java.util.UUID

/**
 * LocalSend v2 UDP discovery DeviceSource used alongside the primary ec0 mDNS/QUIC-TCP engine.
 */
class RealDeviceSource(
    settingsProvider: () -> SettingsState,
    /** Announce download=true when this client hosts the HTTP receiver. */
    private val announceDownload: Boolean = false,
) : DeviceSource {
    private val localsend = LocalsendUdpDiscovery(
        settingsProvider = settingsProvider,
        ownFingerprint = { settingsProvider().ownFingerprint.ifBlank { OWN_FINGERPRINT } },
        downloadProvider = { announceDownload },
    )

    override suspend fun discover(): List<UiDevice> = localsend.discoverSweep()

    companion object {
        val OWN_FINGERPRINT: String = UUID.randomUUID().toString()
    }
}
