/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Feature #10 — Headless Split Architecture (`ec0d` / `ec0 --daemon`):
 *   Runs the full encrypted Continuity Engine, clipboard/notification sync,
 *   PipeWire audio & meeting focus monitors, WebDAV VFS mount, and loopback
 *   authenticated IPC server with ZERO AWT/Compose/Skiko overhead.
 *   Protected by `ServiceCrashLoopWatchdog` against infinite restart storms.
 */
package ec0.desktop.daemon

import ec0.core.engine.services.DiagnosticSeverity
import ec0.core.engine.services.LocalDaemonIpcClient
import ec0.core.engine.services.ServiceCrashLoopWatchdog
import ec0.core.engine.services.SystemHealthDiagnosticsRunner
import ec0.desktop.continuity.ContinuityHubController
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch

object Ec0HeadlessDaemon {
    fun runHeadless() {
        val watchdog = ServiceCrashLoopWatchdog()
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
                System.err.println("ec0d unhandled coroutine error: ${throwable.message ?: throwable.javaClass.simpleName}")
            },
        )
        val shutdownLatch = CountDownLatch(1)
        var hub: ContinuityHubController? = null
        var appState: ec0.desktop.state.AppState? = null
        var bridge: ec0.desktop.ui.DesktopBridge? = null

        Runtime.getRuntime().addShutdownHook(
            Thread({
                runCatching { bridge?.closeAgentBridge() }
                runCatching { hub?.close() }
                scope.cancel()
                shutdownLatch.countDown()
            }, "ec0-daemon-shutdown"),
        )

        try {
            val state = ec0.desktop.state.AppState(scope = scope)
            appState = state
            hub = ContinuityHubController(scope = scope, hasGuiWindow = false)
            hub.start(startMdns = true)
            val headlessBridge = ec0.desktop.ui.DesktopBridge(
                appState = state,
                hub = hub,
                uiScope = scope,
            )
            bridge = headlessBridge
            watchdog.recordHealthyStart()
            val mcpStatus = headlessBridge.mcpBridgeStatus.value
            println("ec0d headless continuity daemon started (port ${hub.node.boundServerPort})")
            if (mcpStatus.running) {
                println("ec0d MCP loopback bridge listening on 127.0.0.1:${mcpStatus.port} (${mcpStatus.bridgeFilePath})")
            }
            shutdownLatch.await()
        } catch (t: Throwable) {
            val backoff = watchdog.recordFailure()
            System.err.println("ec0d fatal error (backoff=${backoff}ms): ${t.message}")
            runCatching { bridge?.closeAgentBridge() }
            runCatching { hub?.close() }
            scope.cancel()
            throw t
        }
    }

    fun runDoctorCli(json: Boolean = false) {
        val runner = SystemHealthDiagnosticsRunner()
        val checks = runner.runAllChecks()
        if (json) {
            val obj = buildJsonObject {
                put("version", "1.0.0")
                put("protocol", 2)
                put("ok_count", checks.count { it.severity == DiagnosticSeverity.OK })
                put("total_count", checks.size)
                put(
                    "checks",
                    kotlinx.serialization.json.buildJsonArray {
                        for (c in checks) {
                            add(
                                buildJsonObject {
                                    put("id", c.id)
                                    put("title", c.title)
                                    put("severity", c.severity.name)
                                    put("summary", c.summary)
                                    put("fix_hint", c.fixHint)
                                },
                            )
                        }
                    },
                )
            }
            println(obj.toString())
            return
        }
        println("ec0 Continuity System Health Diagnostics:")
        for (c in checks) {
            val badge = when (c.severity) {
                DiagnosticSeverity.OK -> "[OK]"
                DiagnosticSeverity.WARN -> "[WARN]"
                DiagnosticSeverity.ERROR -> "[ERR]"
            }
            println("  $badge ${c.title}: ${c.summary}")
            if (c.fixHint.isNotBlank()) {
                println("       Fix: ${c.fixHint}")
            }
        }
    }

    fun sendIpcCommandAndPrint(command: String, payload: kotlinx.serialization.json.JsonObject = buildJsonObject {}): Int {
        val reply = LocalDaemonIpcClient.sendCommandToRunningDaemon(command, payload)
        return if (reply == null) {
            System.err.println("ec0 daemon is not running. Start it with `ec0 --daemon` or launch the ec0 desktop app.")
            1
        } else {
            println(reply)
            0
        }
    }

    fun sendHandoffTabViaIpc(url: String, title: String, mediaPositionSec: Long): Int =
        sendIpcCommandAndPrint(
            command = "handoff_tab",
            payload = buildJsonObject {
                put("url", url)
                put("title", title)
                put("media_position_sec", mediaPositionSec)
            },
        )
}
