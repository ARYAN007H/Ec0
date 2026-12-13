package ec0.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ShelfEntry(
    val text: String,
    val origin: String,
    val sensitive: Boolean,
)

data class PeerInfo(
    val deviceId: String,
    val alias: String,
    val host: String,
    val port: Int,
    val safetyNumber: String = "",
    val platform: String = "",
)

data class Ec0State(
    val nativeLoaded: Boolean = false,
    val engineBanner: String = "ec0 Rust Hyper-Core",
    val deviceId: String = "",
    val alias: String = "Android",
    val lanIp: String = "127.0.0.1",
    val tcpPort: Int = 53318,
    val connected: Boolean = false,
    val transportMode: String = "LAN",
    val peerDeviceId: String? = null,
    val peerAlias: String? = null,
    val safetyNumber: String? = null,
    val epoch: Long = 0,
    val mirrorActive: Boolean = false,
    val sidecarActive: Boolean = false,
    val ucEdge: String = "right",
    val ucEntryEdge: String = "left",
    val cameraActive: Boolean = false,
    val cameraFront: Boolean = false,
    val cameraMic: Boolean = true,
    val audioActive: Boolean = false,
    val clipboardAuto: Boolean = true,
    val focusMode: String = "off",
    val ringing: Boolean = false,
    val qrUri: String = "",
    val activeOtp: String? = null,
    val activeOtpSource: String? = null,
    val statusBanner: String = "Starting Rust engine…",
    val shelf: List<ShelfEntry> = emptyList(),
    val pairedPeers: List<PeerInfo> = emptyList(),
    val discoveredPeers: List<PeerInfo> = emptyList(),
)

data class Ec0Event(
    val type: String,
    val payload: JSONObject,
)

/**
 * Ultra-thin JNI bridge to the full Rust `ec0-runtime` + `ec0-crypto` + `ec0-protocol` engine
 * compiled into `libec0_core.so` (`arm64-v8a` & `x86_64`).
 */
object Ec0NativeBridge {
    val isNativeLoaded: Boolean = runCatching {
        System.loadLibrary("ec0_core")
        true
    }.getOrDefault(false)

    private val _state = MutableStateFlow(Ec0State(nativeLoaded = isNativeLoaded))
    val state: StateFlow<Ec0State> = _state.asStateFlow()

    @JvmStatic external fun nativeEngineBanner(): String
    @JvmStatic external fun nativeStartRuntime(dataDir: String, vfsRoot: String, alias: String, seedHex: String?): String?
    @JvmStatic external fun nativeStopRuntime()
    @JvmStatic external fun nativeGetStateJson(): String?
    @JvmStatic external fun nativeDispatchActionJson(actionJson: String): String?
    @JvmStatic external fun nativePollEventsJson(): String?
    @JvmStatic external fun nativeExtractOtp(title: String, body: String): String?
    @JvmStatic external fun nativeVfsIsInsideRoot(root: String, candidate: String): Boolean

    fun start(dataDir: String, vfsRoot: String, alias: String, seedHex: String? = null): Ec0State {
        if (!isNativeLoaded) {
            val fallback = _state.value.copy(
                alias = alias,
                statusBanner = "Native libec0_core.so unavailable in this environment",
            )
            _state.value = fallback
            return fallback
        }
        val banner = runCatching { nativeEngineBanner() }.getOrDefault("ec0-rust-runtime")
        val json = runCatching { nativeStartRuntime(dataDir, vfsRoot, alias, seedHex) }.getOrNull()
        val parsed = if (json != null) parseStateJson(json, true, banner) else _state.value
        _state.value = parsed
        return parsed
    }

    fun stop() {
        if (isNativeLoaded) runCatching { nativeStopRuntime() }
    }

    fun refresh(): Ec0State {
        if (!isNativeLoaded) return _state.value
        val json = runCatching { nativeGetStateJson() }.getOrNull() ?: return _state.value
        val parsed = parseStateJson(json, true, _state.value.engineBanner)
        _state.value = parsed
        return parsed
    }

    fun dispatch(action: JSONObject): Ec0State {
        if (!isNativeLoaded) return _state.value
        val json = runCatching { nativeDispatchActionJson(action.toString()) }.getOrNull() ?: return _state.value
        val parsed = parseStateJson(json, true, _state.value.engineBanner)
        _state.value = parsed
        return parsed
    }

    fun pollEvents(): List<Ec0Event> {
        if (!isNativeLoaded) return emptyList()
        val raw = runCatching { nativePollEventsJson() }.getOrNull() ?: return emptyList()
        return parseEventsJson(raw)
    }

    fun extractOtp(title: String, body: String): String? =
        if (isNativeLoaded) runCatching { nativeExtractOtp(title, body) }.getOrNull() else null

    fun vfsIsInsideRoot(root: String, candidate: String): Boolean =
        if (isNativeLoaded) runCatching { nativeVfsIsInsideRoot(root, candidate) }.getOrDefault(false) else false

    // Typed command builders matching Rust `ec0_runtime::RuntimeCommand`
    fun cmdSimple(cmd: String): JSONObject = JSONObject().put("cmd", cmd)
    fun cmdPairQr(uri: String): JSONObject = JSONObject().put("cmd", "pair_qr").put("uri", uri)
    fun cmdConnectPeer(host: String, port: Int): JSONObject =
        JSONObject().put("cmd", "connect_peer").put("host", host).put("port", port)
    fun cmdPushClipboard(text: String, origin: String? = null): JSONObject =
        JSONObject().put("cmd", "push_clipboard").put("text", text).apply {
            if (origin != null) put("origin", origin)
        }
    fun cmdSetUcEdge(edge: String): JSONObject = JSONObject().put("cmd", "set_uc_edge").put("edge", edge)
    fun cmdSetFocus(mode: String): JSONObject = JSONObject().put("cmd", "set_focus").put("mode", mode)
    fun cmdSendHandoffUrl(url: String): JSONObject = JSONObject().put("cmd", "send_handoff_url").put("url", url)
    fun cmdSendFile(path: String): JSONObject = JSONObject().put("cmd", "send_file").put("path", path)
    fun cmdRevokePeer(deviceId: String): JSONObject = JSONObject().put("cmd", "revoke_peer").put("device_id", deviceId)
    fun cmdPushNotification(id: String, app: String, title: String, body: String): JSONObject =
        JSONObject().put("cmd", "push_notification")
            .put("id", id).put("app", app).put("title", title).put("body", body)
    fun cmdRemoteInput(action: String, x: Float, y: Float, text: String? = null): JSONObject =
        JSONObject().put("cmd", "send_remote_input")
            .put("action", action).put("x", x.toDouble()).put("y", y.toDouble()).apply {
                if (text != null) put("text", text)
            }

    fun parseStateJson(raw: String, nativeLoaded: Boolean, banner: String): Ec0State {
        val j = JSONObject(raw)
        val otpObj = j.optJSONObject("active_otp")
        val shelfArr = j.optJSONArray("clipboard_shelf") ?: JSONArray()
        val shelf = buildList {
            for (i in 0 until shelfArr.length()) {
                val o = shelfArr.optJSONObject(i) ?: continue
                add(ShelfEntry(o.optString("text"), o.optString("origin"), o.optBoolean("sensitive")))
            }
        }
        val pairedArr = j.optJSONArray("paired_peers") ?: JSONArray()
        val paired = buildList {
            for (i in 0 until pairedArr.length()) {
                val o = pairedArr.optJSONObject(i) ?: continue
                add(
                    PeerInfo(
                        deviceId = o.optString("device_id"),
                        alias = o.optString("alias"),
                        host = o.optString("last_host", "127.0.0.1"),
                        port = o.optInt("last_port", 53318),
                        safetyNumber = o.optString("safety_number"),
                    ),
                )
            }
        }
        val discArr = j.optJSONArray("discovered_peers") ?: JSONArray()
        val discovered = buildList {
            for (i in 0 until discArr.length()) {
                val o = discArr.optJSONObject(i) ?: continue
                add(
                    PeerInfo(
                        deviceId = o.optString("device_id"),
                        alias = o.optString("alias"),
                        host = o.optString("host"),
                        port = o.optInt("port", 53318),
                        platform = o.optString("platform"),
                    ),
                )
            }
        }
        return Ec0State(
            nativeLoaded = nativeLoaded,
            engineBanner = banner,
            deviceId = j.optString("device_id"),
            alias = j.optString("alias", "Android"),
            lanIp = j.optString("lan_ip", "127.0.0.1"),
            tcpPort = j.optInt("tcp_port", 53318),
            connected = j.optBoolean("connected"),
            transportMode = j.optString("transport_mode", "LAN"),
            peerDeviceId = j.optString("peer_device_id").takeIf { it.isNotEmpty() && it != "null" },
            peerAlias = j.optString("peer_alias").takeIf { it.isNotEmpty() && it != "null" },
            safetyNumber = j.optString("safety_number").takeIf { it.isNotEmpty() && it != "null" },
            epoch = j.optLong("epoch", 0L),
            mirrorActive = j.optBoolean("mirror_active"),
            sidecarActive = j.optBoolean("sidecar_active"),
            ucEdge = j.optString("uc_edge", "right"),
            ucEntryEdge = j.optString("uc_entry_edge", "left"),
            cameraActive = j.optBoolean("camera_active"),
            cameraFront = j.optBoolean("camera_front"),
            cameraMic = j.optBoolean("camera_mic", true),
            audioActive = j.optBoolean("audio_active"),
            clipboardAuto = j.optBoolean("clipboard_auto", true),
            focusMode = j.optString("focus_mode", "off"),
            ringing = j.optBoolean("ringing"),
            qrUri = j.optString("qr_uri"),
            activeOtp = otpObj?.optString("code")?.takeIf { it.isNotEmpty() },
            activeOtpSource = otpObj?.optString("source")?.takeIf { it.isNotEmpty() },
            statusBanner = j.optString("status_banner", "Ready"),
            shelf = shelf,
            pairedPeers = paired,
            discoveredPeers = discovered,
        )
    }

    fun parseEventsJson(raw: String): List<Ec0Event> {
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val t = o.optString("type")
                if (t.isNotEmpty()) add(Ec0Event(t, o))
            }
        }
    }
}
