package app.budget4.companion

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreshnessTest {
    private val now: Long = Instant.parse("2026-12-08T20:00:00Z").toEpochMilli()
    private val hour = 60L * 60 * 1000

    private fun at(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    @Test
    fun no_snapshot_means_no_data() {
        assertTrue(FreshnessRule.check(null, at(now), now) is Freshness.NoData)
    }

    @Test
    fun a_recent_snapshot_and_heartbeat_are_up_to_date() {
        val result = FreshnessRule.check(at(now - hour), at(now - 60_000), now)
        assertTrue(result is Freshness.UpToDate)
        assertEquals(Instant.ofEpochMilli(now - hour), (result as Freshness.UpToDate).asOf)
    }

    @Test
    fun exactly_six_hours_is_still_fresh_and_one_more_millisecond_is_not() {
        val sixHours = FreshnessRule.LIMIT_HOURS * hour
        assertTrue(FreshnessRule.check(at(now - sixHours), at(now), now) is Freshness.UpToDate)
        assertTrue(FreshnessRule.check(at(now - sixHours - 1), at(now), now) is Freshness.Stale)
    }

    @Test
    fun an_old_snapshot_with_a_running_desktop_is_stale() {
        val result = FreshnessRule.check(at(now - 7 * hour), at(now - 60_000), now)
        assertTrue(result is Freshness.Stale)
    }

    @Test
    fun an_old_heartbeat_means_the_desktop_was_not_seen() {
        val result = FreshnessRule.check(at(now - hour), at(now - 7 * hour), now)
        assertTrue(result is Freshness.DesktopNotSeen)
        assertEquals(Instant.ofEpochMilli(now - 7 * hour), (result as Freshness.DesktopNotSeen).seen)
    }

    @Test
    fun a_missing_heartbeat_means_not_seen_with_no_time() {
        val result = FreshnessRule.check(at(now - hour), null, now)
        assertEquals(null, (result as Freshness.DesktopNotSeen).seen)
    }

    @Test
    fun unreadable_times_count_as_missing() {
        assertTrue(FreshnessRule.check("not a time", at(now), now) is Freshness.NoData)
    }
}
