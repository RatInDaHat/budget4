package app.budget4.companion

import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExchangeTest {

    private fun entry(id: String, amount: Double = -4.5) =
        Entry(id = id, created = "2026-12-08T09:00:00Z", account = "acct", date = "2026-12-08", amount = amount, payee = "Shop")

    @Test
    fun inbox_lines_round_trip_and_bad_lines_are_skipped() {
        val text = listOf(
            SyncJson.encodeToString(entry("a")),
            "",
            "{not json",
            SyncJson.encodeToString(entry("b")),
        ).joinToString("\n")

        val parsed = Exchange.parseInbox(text)

        assertEquals(listOf("a", "b"), parsed.map { it.id })
        assertEquals(-4.5, parsed[0].amount, 0.0)
    }

    @Test
    fun entry_writes_null_fields_the_desktop_expects() {
        val line = SyncJson.encodeToString(entry("x"))
        assertTrue(line.contains("\"category\":null"))
        assertTrue(line.contains("\"memo\":null"))
    }

    @Test
    fun waiting_and_received_split_hides_rejected_and_approved_entries() {
        val sent = listOf(entry("a"), entry("b"), entry("c"), entry("d"), entry("e"))
        val ack = Ack(importedIds = listOf("a", "b", "c", "e"), rejectedIds = listOf("c"), approvedIds = listOf("a", "e"))

        val (waiting, received) = Exchange.waitingAndReceived(sent, ack)

        assertEquals(listOf("d"), waiting.map { it.id })
        assertEquals(listOf("b"), received.map { it.id })
    }

    @Test
    fun approved_entries_drop_out_once_the_desktop_reports_them() {
        val sent = listOf(entry("a"))
        val (waiting, received) = Exchange.waitingAndReceived(sent, Ack(importedIds = listOf("a"), approvedIds = listOf("a")))
        assertTrue(waiting.isEmpty())
        assertTrue(received.isEmpty())
    }

    @Test
    fun without_an_ack_everything_is_waiting() {
        val (waiting, received) = Exchange.waitingAndReceived(listOf(entry("a")), null)
        assertEquals(1, waiting.size)
        assertTrue(received.isEmpty())
    }

    @Test
    fun amounts_accept_commas_and_reject_zero_or_junk() {
        assertEquals(12.34, Exchange.parseAmount("12,34")!!, 0.0)
        assertEquals(1000.5, Exchange.parseAmount(" 1000.50 ")!!, 0.0)
        assertNull(Exchange.parseAmount("0"))
        assertNull(Exchange.parseAmount("abc"))
        assertNull(Exchange.parseAmount(""))
    }

    @Test
    fun dates_must_be_real_calendar_dates() {
        assertTrue(Exchange.validDate("2026-12-08"))
        assertFalse(Exchange.validDate("2026-02-31"))
        assertFalse(Exchange.validDate("08/12/2026"))
    }

    @Test
    fun a_snapshot_decodes_with_unknown_fields_ignored() {
        val text = """{"v":1,"generated":"2026-12-08T20:00:00Z","accounts":[{"id":"a","name":"Checking","balance":1.5,"clearedBalance":1.0,"extra":true}],"futureField":[1,2]}"""
        val snap = SyncJson.decodeFromString<Snapshot>(text)
        assertEquals("Checking", snap.accounts[0].name)
        assertEquals(1.5, snap.accounts[0].balance, 0.0)
        assertTrue(snap.recent.isEmpty())
    }

    @Test
    fun ack_decodes_from_the_desktop_shape() {
        val text = """{"v":1,"updated":"2026-12-08T20:01:10Z","importedIds":["ph-1","ph-2"],"rejectedIds":["ph-2"],"approvedIds":["ph-1"],"lastLine":4}"""
        val ack = SyncJson.decodeFromString<Ack>(text)
        assertEquals(listOf("ph-1", "ph-2"), ack.importedIds)
        assertEquals(listOf("ph-2"), ack.rejectedIds)
        assertEquals(listOf("ph-1"), ack.approvedIds)
        assertEquals(4, ack.lastLine)
    }

}
