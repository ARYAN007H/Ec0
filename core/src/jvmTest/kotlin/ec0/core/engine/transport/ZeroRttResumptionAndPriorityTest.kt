/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 */
package ec0.core.engine.transport

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ZeroRttResumptionAndPriorityTest {

    @Test
    fun zeroRttTicketSealsOpensAndRejectsReplayTamperAndExpiry() {
        var now = 10_000L
        val mgr = ZeroRttResumptionManager(clockMs = { now })
        val psk = ByteArray(32) { (it * 7 + 3).toByte() }

        val sealed = mgr.issueTicket(
            peerDeviceId = "Pixel-9-Pro",
            epoch = 4,
            resumePsk32 = psk,
            ttlMs = 30_000L,
        )
        assertEquals(ZeroRttResumptionManager.EXPECTED_WIRE_LEN, sealed.wireBytes.size)

        // Wrong peer rejected without consuming ticket
        assertNull(mgr.verifyAndConsumeTicket(sealed.wireBytes, "Other-Device"))

        // Tampered wire byte rejected
        val tampered = sealed.wireBytes.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        assertNull(mgr.verifyAndConsumeTicket(tampered, "pixel-9-pro"))

        // First valid verify succeeds
        val opened = mgr.verifyAndConsumeTicket(sealed.wireBytes, "pixel-9-pro")
        assertNotNull(opened)
        assertEquals(sealed.ticketIdHex, opened.ticketIdHex)
        assertEquals(4, opened.epoch)
        assertContentEquals(psk, opened.resumePsk32)

        // Immediate replay rejected
        assertNull(mgr.verifyAndConsumeTicket(sealed.wireBytes, "pixel-9-pro"))

        // Early-data key derivation is deterministic
        val k1 = mgr.deriveEarlyDataKey(opened.resumePsk32, opened.ticketIdHex)
        val k2 = mgr.deriveEarlyDataKey(psk, sealed.ticketIdHex)
        assertContentEquals(k1, k2)

        // Expired ticket rejected
        val shortTicket = mgr.issueTicket("Pixel-9-Pro", epoch = 5, ttlMs = 5_000L)
        now += 6_000L
        assertNull(mgr.verifyAndConsumeTicket(shortTicket.wireBytes, "Pixel-9-Pro"))
    }

    @Test
    fun priorityMultiplexerPreemptsBulkWithoutStarvation() {
        val mux = PriorityFrameMultiplexer<String>(maxHighPriorityBurstBeforeBulk = 3)
        repeat(5) { mux.enqueue(OutboundFramePriority.BULK_FILE, "bulk-$it") }
        repeat(4) { mux.enqueue(OutboundFramePriority.CONTROL_HIGH, "ctrl-$it") }
        repeat(2) { mux.enqueue(OutboundFramePriority.INPUT_REALTIME, "input-$it") }

        val order = buildList {
            while (true) {
                val next = mux.pollNext() ?: break
                add(next.payload)
            }
        }
        // First 3 high-priority control frames jump ahead of bulk, then anti-starvation admits bulk-0!
        assertEquals(
            listOf("ctrl-0", "ctrl-1", "ctrl-2", "bulk-0", "ctrl-3", "input-0", "input-1", "bulk-1", "bulk-2", "bulk-3", "bulk-4"),
            order,
        )
        val stats = mux.stats()
        assertEquals(4L, stats.dispatchedControl)
        assertEquals(2L, stats.dispatchedInput)
        assertEquals(5L, stats.dispatchedBulk)
    }
}
