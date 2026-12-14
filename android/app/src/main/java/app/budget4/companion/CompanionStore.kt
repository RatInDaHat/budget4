package app.budget4.companion

import android.content.Context
import android.net.Uri
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.encodeToString

/** Pure parsing and bookkeeping, kept apart from Android so it can be unit tested. */
object Exchange {
    /** The entries in an inbox file. Blank and unreadable lines are skipped. */
    fun parseInbox(text: String): List<Entry> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line -> runCatching { SyncJson.decodeFromString<Entry>(line) }.getOrNull() }
        .toList()

    /**
     * Splits what this phone sent into entries the desktop has not taken yet (waiting), and entries
     * it has taken but not approved (received). Approved entries are in the budget now, so they are
     * left out, as are rejected ones: the desktop dropped those, and the phone says nothing.
     */
    fun waitingAndReceived(sent: List<Entry>, ack: Ack?): Pair<List<Entry>, List<Entry>> {
        val rejected = ack?.rejectedIds?.toSet().orEmpty()
        val received = ack?.importedIds?.toSet().orEmpty()
        val approved = ack?.approvedIds?.toSet().orEmpty()
        val open = sent.filter { it.id !in rejected && it.id !in approved }
        return open.filter { it.id !in received } to open.filter { it.id in received }
    }

    /** Whether a typed date is a real calendar date (YYYY-MM-DD). */
    fun validDate(text: String): Boolean = runCatching { LocalDate.parse(text) }.isSuccess

    /** Parses a typed amount. Accepts "12.34" and "12,34"; the sign is set by the Money in switch. */
    fun parseAmount(text: String): Double? {
        val cleaned = text.trim().replace(',', '.').replace(" ", "")
        val value = cleaned.toDoubleOrNull() ?: return null
        return if (value.isFinite() && value != 0.0) Math.round(value * 100) / 100.0 else null
    }
}

/** Everything the desktop wrote, plus this phone's own entries. Any part may be missing. */
data class Loaded(
    val snapshot: Snapshot?,
    val heartbeat: Heartbeat?,
    val ack: Ack?,
    val sent: List<Entry>,
)

/**
 * This phone's side of the exchange: its inbox file, its status file, and the desktop's files.
 * The phone never writes anything else, and never touches the budget.
 */
class CompanionStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)

    /** Random per install. Names this phone's files, so two phones never write the same one. */
    val phoneId: String
        get() {
            prefs.getString(KEY_PHONE, null)?.let { return it }
            // The first part of a UUID: hex digits only, which the desktop accepts in file names.
            val id = UUID.randomUUID().toString().substringBefore('-')
            prefs.edit().putString(KEY_PHONE, id).apply()
            return id
        }

    var folderUri: Uri?
        get() = prefs.getString(KEY_FOLDER, null)?.let(Uri::parse)
        set(value) {
            prefs.edit().putString(KEY_FOLDER, value?.toString()).apply()
        }

    private fun folder(): SharedFolder {
        val uri = folderUri ?: throw IOException("Choose the Syncthing folder first.")
        return SharedFolder(context, uri)
    }

    private val inboxPath get() = "inbox/$phoneId.jsonl"

    /** Reads everything the desktop has written so far. Missing or unreadable files come back empty. */
    fun load(): Loaded {
        val folder = folderUri?.let { SharedFolder(context, it) } ?: return Loaded(null, null, null, emptyList())
        fun <T> read(path: String, decode: (String) -> T): T? = runCatching { folder.readText(path)?.let(decode) }.getOrNull()
        return Loaded(
            snapshot = read("view/snapshot.json") { SyncJson.decodeFromString<Snapshot>(it) },
            heartbeat = read("status/desktop.json") { SyncJson.decodeFromString<Heartbeat>(it) },
            ack = read("acks/$phoneId.json") { SyncJson.decodeFromString<Ack>(it) },
            sent = runCatching { folder.readText(inboxPath)?.let(Exchange::parseInbox) }.getOrNull().orEmpty(),
        )
    }

    /** Adds an entry to this phone's inbox. Returns it so the screen can show it straight away. */
    fun addEntry(
        account: String,
        date: String,
        amount: Double,
        payee: String?,
        memo: String?,
        category: String?,
    ): Entry {
        val entry = Entry(
            id = UUID.randomUUID().toString(),
            created = Instant.now().toString(),
            account = account,
            date = date,
            amount = amount,
            payee = payee?.trim()?.ifEmpty { null },
            memo = memo?.trim()?.ifEmpty { null },
            category = category,
        )
        folder().appendLine(inboxPath, SyncJson.encodeToString(entry))
        return entry
    }

    /** Tells the desktop when this phone last looked, so it can show "phone last seen". */
    fun markSeen(nowMs: Long) {
        val body = SyncJson.encodeToString(PhoneStatus(updated = Instant.ofEpochMilli(nowMs).toString()))
        folder().writeText("status/$phoneId.json", body)
    }

    private companion object {
        const val KEY_PHONE = "phoneId"
        const val KEY_FOLDER = "folderUri"
    }
}
