package ec0.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RustShellUnitTest {
    @Test
    fun parseStateJsonRoundTripsOppositeEdgeAndOtpFields() {
        val raw = """
            {
              "device_id": "abc123",
              "alias": "Pixel 9",
              "lan_ip": "192.168.1.42",
              "tcp_port": 53318,
              "connected": true,
              "transport_mode": "Direct LAN",
              "peer_device_id": "desk99",
              "peer_alias": "ThinkPad-GPUI",
              "safety_number": "1234 · 5678 · 9012 · 3456",
              "epoch": 2,
              "mirror_active": false,
              "sidecar_active": true,
              "uc_edge": "right",
              "uc_entry_edge": "left",
              "camera_active": false,
              "camera_front": false,
              "camera_mic": true,
              "audio_active": false,
              "clipboard_auto": true,
              "focus_mode": "work",
              "ringing": false,
              "qr_uri": "ec0://pair?v=2&id=abc123",
              "active_otp": { "code": "482910", "source": "Bank", "expires_at_ms": 999999 },
              "clipboard_shelf": [
                { "text": "sk-secret1234567890", "origin": "ThinkPad-GPUI", "sensitive": true }
              ],
              "paired_peers": [
                { "device_id": "desk99", "alias": "ThinkPad-GPUI", "last_host": "192.168.1.10", "last_port": 53318, "safety_number": "1234 · 5678 · 9012 · 3456" }
              ],
              "discovered_peers": [],
              "status_banner": "Connected"
            }
        """.trimIndent()

        val st = Ec0NativeBridge.parseStateJson(raw, nativeLoaded = true, banner = "ec0-rust")
        assertTrue(st.connected)
        assertEquals("ThinkPad-GPUI", st.peerAlias)
        assertEquals("right", st.ucEdge)
        assertEquals("left", st.ucEntryEdge)
        assertTrue(st.sidecarActive)
        assertEquals("482910", st.activeOtp)
        assertEquals(1, st.shelf.size)
        assertTrue(st.shelf[0].sensitive)
        assertEquals(1, st.pairedPeers.size)
    }

    @Test
    fun commandBuildersMatchRustRuntimeCommandSchema() {
        val pair = Ec0NativeBridge.cmdPairQr("ec0://pair?v=2&id=1")
        assertEquals("pair_qr", pair.getString("cmd"))
        assertEquals("ec0://pair?v=2&id=1", pair.getString("uri"))

        val uc = Ec0NativeBridge.cmdSetUcEdge("left")
        assertEquals("set_uc_edge", uc.getString("cmd"))
        assertEquals("left", uc.getString("edge"))

        val input = Ec0NativeBridge.cmdRemoteInput("tap", 0.25f, 0.75f)
        assertEquals("send_remote_input", input.getString("cmd"))
        assertEquals("tap", input.getString("action"))
    }

    @Test
    fun parseEventsJsonExtractsTypedEvents() {
        val events = Ec0NativeBridge.parseEventsJson(
            """[{"type":"ring_phone","active":true},{"type":"sidecar_changed","active":true}]""",
        )
        assertEquals(2, events.size)
        assertEquals("ring_phone", events[0].type)
        assertTrue(events[0].payload.getBoolean("active"))
        assertEquals("sidecar_changed", events[1].type)
    }

    @Test
    fun distributionFlavorFlagsAreConsistent() {
        if (BuildConfig.DISTRIBUTION_CHANNEL == "play") {
            assertEquals(false, BuildConfig.ENABLE_SMS_CONTINUITY)
            assertEquals(false, BuildConfig.ENABLE_ALL_FILES_STORAGE)
        } else {
            assertEquals("direct", BuildConfig.DISTRIBUTION_CHANNEL)
            assertEquals(true, BuildConfig.ENABLE_SMS_CONTINUITY)
            assertEquals(true, BuildConfig.ENABLE_ALL_FILES_STORAGE)
        }
    }
}
