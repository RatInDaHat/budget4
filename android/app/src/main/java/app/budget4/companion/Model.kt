package app.budget4.companion

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant

/**
 * The files shared with the desktop. The shapes follow docs/companion-sync.md; the desktop is the
 * other end of every one of them.
 */
val SyncJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

/** One line of this phone's inbox file (`inbox/<phone>.jsonl`). Only ever appended. */
@Serializable
data class Entry(
    val v: Int = 1,
    val id: String,
    val created: String,
    val account: String,
    val date: String,
    val amount: Double,
    val payee: String? = null,
    val memo: String? = null,
    val category: String? = null,
)

/** `view/snapshot.json`, written by the desktop. */
@Serializable
data class Snapshot(
    val v: Int = 1,
    val generated: String,
    val accounts: List<AccountSnap> = emptyList(),
    val recent: List<TxnSnap> = emptyList(),
    val scheduled: List<SchedSnap> = emptyList(),
    val payees: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
)

@Serializable
data class AccountSnap(
    val id: String,
    val name: String,
    val onBudget: Boolean = true,
    val balance: Double = 0.0,
    val clearedBalance: Double = 0.0,
)

@Serializable
data class TxnSnap(
    val id: String,
    val accountId: String? = null,
    val date: String,
    val payee: String? = null,
    val category: String? = null,
    val memo: String? = null,
    val amount: Double,
    val accepted: Boolean = true,
)

@Serializable
data class SchedSnap(
    val id: String,
    val accountId: String? = null,
    val date: String,
    val payee: String? = null,
    val amount: Double,
    val frequency: String = "Monthly",
)

/** `status/desktop.json`: written every few minutes while the desktop is open. */
@Serializable
data class Heartbeat(val v: Int = 1, val updated: String, val version: String = "")

/** `acks/<phone>.json`: what the desktop has taken from this phone. */
@Serializable
data class Ack(
    val v: Int = 1,
    val updated: String = "",
    val importedIds: List<String> = emptyList(),
    val rejectedIds: List<String> = emptyList(),
    val approvedIds: List<String> = emptyList(),
    val lastLine: Int = 0,
)

/** `status/<phone>.json`: this phone's last-seen time, read by the desktop. */
@Serializable
data class PhoneStatus(val v: Int = 1, val updated: String)

/** How fresh the desktop's data is, as the phone shows it. */
sealed interface Freshness {
    /** Nothing has come from the desktop yet. */
    data object NoData : Freshness

    /** The desktop was last seen this long ago (or never, when [seen] is null). */
    data class DesktopNotSeen(val seen: Instant?) : Freshness

    /** The desktop is running but the snapshot is older than the limit. */
    data class Stale(val asOf: Instant) : Freshness

    data class UpToDate(val asOf: Instant) : Freshness
}

object FreshnessRule {
    /** Older than this and the phone shows a warning. */
    const val LIMIT_HOURS = 6L

    fun check(snapshotGenerated: String?, heartbeatUpdated: String?, nowMs: Long): Freshness {
        val snapshotAt = parse(snapshotGenerated)
        val seenAt = parse(heartbeatUpdated)
        val limitMs = LIMIT_HOURS * 60 * 60 * 1000
        return when {
            snapshotAt == null -> Freshness.NoData
            seenAt == null || nowMs - seenAt.toEpochMilli() > limitMs -> Freshness.DesktopNotSeen(seenAt)
            nowMs - snapshotAt.toEpochMilli() > limitMs -> Freshness.Stale(snapshotAt)
            else -> Freshness.UpToDate(snapshotAt)
        }
    }

    private fun parse(text: String?): Instant? = text?.let { runCatching { Instant.parse(it) }.getOrNull() }
}
