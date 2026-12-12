/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * Linux Hardware Video Decoder Probe (VA-API / NVDEC / Vulkan -> Software fallback):
 *   - Probes GPU render nodes (`/dev/dri/renderD*`, `/dev/nvidiactl`) and `ffmpeg -hwaccels`
 *     using argv-only execution (zero shell invocation).
 *   - Produces validated `ffmpeg` hardware-acceleration argument prefixes with automatic
 *     fallback to CPU software decode when no GPU decoder is available.
 */
package ec0.core.engine.linux

import java.io.File

enum class HardwareVideoAccel(val wireName: String, val label: String) {
    NVDEC("nvdec", "NVIDIA NVDEC (CUDA)"),
    VAAPI("vaapi", "VA-API (Intel / AMD GPU)"),
    VULKAN("vulkan", "Vulkan Video"),
    SOFTWARE("software", "CPU Software"),
}

data class HardwareVideoDecoderReport(
    val selected: HardwareVideoAccel,
    val renderDevicePath: String? = null,
    val availableBackends: Set<HardwareVideoAccel> = setOf(HardwareVideoAccel.SOFTWARE),
)

object LinuxHardwareVideoDecoderProbe {
    private val SAFE_RENDER_NODE = Regex("^/dev/dri/renderD[0-9]{2,4}$")

    fun probe(
        executor: BinaryCommandExecutor = SystemBinaryCommandExecutor,
        ffmpegBinary: String = "ffmpeg",
        renderNodesProvider: () -> List<String> = { defaultRenderNodes() },
        nvidiaPresentProvider: () -> Boolean = { File("/dev/nvidiactl").exists() },
    ): HardwareVideoDecoderReport {
        val hwaccelsRes = runCatching {
            executor.execute(listOf(ffmpegBinary, "-hide_banner", "-hwaccels"), timeoutMs = 2_000L)
        }.getOrNull()

        val reported = if (hwaccelsRes != null && hwaccelsRes.exitCode == 0) {
            parseFfmpegHwaccels(hwaccelsRes.stdoutUtf8)
        } else {
            emptySet()
        }

        val renderNode = renderNodesProvider()
            .map { it.trim() }
            .firstOrNull { SAFE_RENDER_NODE.matches(it) }
        val hasNvidia = nvidiaPresentProvider()

        return selectBestDecoder(
            ffmpegHwaccels = reported,
            renderDevicePath = renderNode,
            nvidiaPresent = hasNvidia,
        )
    }

    /** Pure deterministic decoder selection logic (unit-testable without GPU hardware). */
    fun selectBestDecoder(
        ffmpegHwaccels: Set<String>,
        renderDevicePath: String?,
        nvidiaPresent: Boolean,
    ): HardwareVideoDecoderReport {
        val normalized = ffmpegHwaccels.map { it.trim().lowercase() }.toSet()
        val safeRender = renderDevicePath?.trim()?.takeIf { SAFE_RENDER_NODE.matches(it) }
        val available = linkedSetOf<HardwareVideoAccel>()

        if (nvidiaPresent && ("cuda" in normalized || "nvdec" in normalized)) {
            available.add(HardwareVideoAccel.NVDEC)
        }
        if (safeRender != null && "vaapi" in normalized) {
            available.add(HardwareVideoAccel.VAAPI)
        }
        if (safeRender != null && "vulkan" in normalized) {
            available.add(HardwareVideoAccel.VULKAN)
        }
        available.add(HardwareVideoAccel.SOFTWARE)

        val selected = available.first()
        return HardwareVideoDecoderReport(
            selected = selected,
            renderDevicePath = safeRender,
            availableBackends = available,
        )
    }

    /** Parses `ffmpeg -hwaccels` stdout lines into lowercase backend names. */
    fun parseFfmpegHwaccels(stdout: String): Set<String> = stdout
        .lineSequence()
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && !it.startsWith("hardware acceleration") && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        .toSet()

    /** Returns safe `ffmpeg` input-side hardware decode arguments for the selected backend. */
    fun buildFfmpegHwDecodeArgs(report: HardwareVideoDecoderReport): List<String> = when (report.selected) {
        HardwareVideoAccel.NVDEC -> listOf("-hwaccel", "cuda")
        HardwareVideoAccel.VAAPI -> {
            val dev = report.renderDevicePath?.takeIf { SAFE_RENDER_NODE.matches(it) }
            if (dev != null) {
                listOf("-hwaccel", "vaapi", "-hwaccel_device", dev)
            } else {
                emptyList()
            }
        }
        HardwareVideoAccel.VULKAN -> listOf("-hwaccel", "vulkan")
        HardwareVideoAccel.SOFTWARE -> emptyList()
    }

    private fun defaultRenderNodes(): List<String> {
        val dri = File("/dev/dri")
        if (!dri.isDirectory) return emptyList()
        return dri.listFiles()
            ?.filter { it.name.startsWith("renderD") && it.canRead() }
            ?.sortedBy { it.name }
            ?.map { it.absolutePath }
            ?: emptyList()
    }
}
