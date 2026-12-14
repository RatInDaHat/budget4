package app.budget4.companion

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = CompanionStore(this)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxWidth()) {
                    App(store)
                }
            }
        }
    }
}

@Composable
private fun App(store: CompanionStore) {
    var folder by remember { mutableStateOf(store.folderUri) }
    if (folder == null) {
        SetupScreen { uri ->
            store.folderUri = uri
            folder = uri
        }
    } else {
        HomeScreen(store = store, onChangeFolder = {
            store.folderUri = null
            folder = null
        })
    }
}

@Composable
private fun SetupScreen(onChosen: (Uri) -> Unit) {
    val resolver: ContentResolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            // Keep access across restarts, so the folder doesn't have to be picked again.
            resolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            onChosen(uri)
        }
    }
    Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
        Text("Set up Budget4", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(
            "Choose the folder that Syncthing shares with your computer. Quick entries go there, and the " +
                "computer puts its budget summary there for you to read.",
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Nothing is sent to a server. The budget itself stays on the computer.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = { picker.launch(null) }) { Text("Choose Syncthing folder") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(store: CompanionStore, onChangeFolder: () -> Unit) {
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<Loaded?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            try {
                loaded = withContext(Dispatchers.IO) {
                    store.markSeen(System.currentTimeMillis())
                    store.load()
                }
                error = null
            } catch (e: Exception) {
                error = e.message ?: "Couldn't read the shared folder."
            }
        }
    }

    // Reads again each time the app comes to the front, so the status is current.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Budget4") },
                actions = {
                    TextButton(onClick = { refresh() }) { Text("Refresh") }
                    TextButton(onClick = onChangeFolder) { Text("Folder") }
                },
            )
        },
        floatingActionButton = {
            val snapshot = loaded?.snapshot
            Button(
                onClick = { adding = true },
                enabled = snapshot != null && snapshot.accounts.isNotEmpty(),
            ) { Text("Add entry") }
        },
    ) { padding ->
        val snapshot = loaded?.snapshot
        LazyColumn(
            modifier = Modifier.padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { StatusCard(loaded) }
            message?.let { item { Text(it, style = MaterialTheme.typography.bodyMedium) } }
            error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }

            loaded?.let { l ->
                val (waiting, received) = Exchange.waitingAndReceived(l.sent, l.ack)
                if (waiting.isNotEmpty() || received.isNotEmpty()) {
                    item { SectionTitle("Your entries") }
                    items(waiting) { EntryRow(it, "Waiting to reach the computer") }
                    items(received) { EntryRow(it, "Received, waiting for approval") }
                }
            }

            if (snapshot != null) {
                item { SectionTitle("Accounts") }
                items(snapshot.accounts) { a ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(a.name, modifier = Modifier.weight(1f))
                        Text(money(a.balance), fontWeight = FontWeight.Medium)
                    }
                }
                item { SectionTitle("Upcoming") }
                val upcoming = snapshot.scheduled.sortedBy { it.date }.take(10)
                if (upcoming.isEmpty()) item { Text("Nothing scheduled.", style = MaterialTheme.typography.bodySmall) }
                items(upcoming) { s ->
                    TxnLine(date = s.date, title = s.payee ?: "(no payee)", amount = s.amount, detail = s.frequency)
                }
                item { SectionTitle("Recent") }
                items(snapshot.recent.take(30)) { t ->
                    TxnLine(date = t.date, title = t.payee ?: "(no payee)", amount = t.amount, detail = t.category ?: "No category")
                }
            } else if (loaded != null) {
                item {
                    Text(
                        "No budget data from the computer yet. Open Budget4 there with this folder set.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }

    val snapshot = loaded?.snapshot
    if (adding && snapshot != null) {
        AddEntryDialog(
            snapshot = snapshot,
            store = store,
            onDone = { text ->
                adding = false
                if (text != null) message = text
                refresh()
            },
        )
    }
}

@Composable
private fun StatusCard(loaded: Loaded?) {
    val now = System.currentTimeMillis()
    val freshness = FreshnessRule.check(loaded?.snapshot?.generated, loaded?.heartbeat?.updated, now)
    val (text, color) = when (freshness) {
        is Freshness.NoData -> "No data from the computer yet." to MaterialTheme.colorScheme.surfaceVariant
        is Freshness.DesktopNotSeen -> {
            val seen = freshness.seen?.let(::atTime) ?: "never"
            "Computer not seen since $seen. Balances may be out of date." to MaterialTheme.colorScheme.errorContainer
        }
        is Freshness.Stale -> "Last update was ${atTime(freshness.asOf)}, over ${FreshnessRule.LIMIT_HOURS} hours ago." to
            MaterialTheme.colorScheme.tertiaryContainer
        is Freshness.UpToDate -> "Up to date, as of ${atTime(freshness.asOf)}." to MaterialTheme.colorScheme.secondaryContainer
    }
    Card(colors = CardDefaults.cardColors(containerColor = color), modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(12.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Spacer(Modifier.height(8.dp))
    Text(text, style = MaterialTheme.typography.titleMedium)
    HorizontalDivider()
}

@Composable
private fun EntryRow(e: Entry, status: String) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(e.payee ?: "(no payee)", modifier = Modifier.weight(1f))
            Text(money(e.amount))
        }
        Text("${e.date} · $status", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun TxnLine(date: String, title: String, amount: Double, detail: String) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, modifier = Modifier.weight(1f))
            Text(money(amount))
        }
        Text("${shortDate(date)} · $detail", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AddEntryDialog(snapshot: Snapshot, store: CompanionStore, onDone: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val accounts = snapshot.accounts
    var accountId by remember { mutableStateOf(accounts.firstOrNull { it.onBudget }?.id ?: accounts.first().id) }
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    var amountText by remember { mutableStateOf("") }
    var moneyIn by remember { mutableStateOf(false) }
    var payee by remember { mutableStateOf("") }
    var memo by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    val payeeMatches = remember(payee, snapshot.payees) {
        if (payee.isBlank()) emptyList() else snapshot.payees.filter { it.contains(payee, ignoreCase = true) && it != payee }.take(6)
    }
    val categoryMatches = snapshot.categories.filter { c ->
        category == null || c.contains(category.orEmpty(), ignoreCase = true)
    }.take(12)

    AlertDialog(
        onDismissRequest = { if (!saving) onDone(null) },
        title = { Text("New entry") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Account", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(accounts) { a ->
                        FilterChip(
                            selected = a.id == accountId,
                            onClick = { accountId = a.id },
                            label = { Text(a.name) },
                        )
                    }
                }
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it },
                    label = { Text("Date (YYYY-MM-DD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = amountText,
                        onValueChange = { amountText = it },
                        label = { Text("Amount") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    Text("  Money in", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = moneyIn, onCheckedChange = { moneyIn = it })
                }
                OutlinedTextField(
                    value = payee,
                    onValueChange = { payee = it },
                    label = { Text("Payee") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (payeeMatches.isNotEmpty()) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(payeeMatches) { name -> AssistChip(onClick = { payee = name }, label = { Text(name) }) }
                    }
                }
                OutlinedTextField(
                    value = category ?: "",
                    onValueChange = { category = it.ifEmpty { null } },
                    label = { Text("Category (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (categoryMatches.isNotEmpty() && category != null && category != "") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(categoryMatches) { name -> AssistChip(onClick = { category = name }, label = { Text(name) }) }
                    }
                }
                OutlinedTextField(
                    value = memo,
                    onValueChange = { memo = it },
                    label = { Text("Memo (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Text(
                    "The computer adds it as an unapproved entry; you approve it there.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    val amount = Exchange.parseAmount(amountText)
                    problem = when {
                        !Exchange.validDate(date) -> "Enter the date as YYYY-MM-DD."
                        amount == null -> "Enter an amount."
                        else -> null
                    }
                    if (problem != null) return@TextButton
                    val signed = if (moneyIn) amount!! else -amount!!
                    saving = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                store.addEntry(accountId, date, signed, payee, memo, category)
                            }
                            onDone("Entry sent. It reaches the computer the next time both are online.")
                        } catch (e: Exception) {
                            problem = e.message ?: "Couldn't save the entry."
                            saving = false
                        }
                    }
                },
            ) { Text("Save") }
        },
        dismissButton = { OutlinedButton(onClick = { onDone(null) }, enabled = !saving) { Text("Cancel") } },
    )
}

private val shortFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())
private val whenFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.getDefault()).withZone(ZoneId.systemDefault())

private fun atTime(instant: java.time.Instant): String = whenFormat.format(instant)

private fun shortDate(iso: String): String = runCatching { LocalDate.parse(iso).format(shortFormat) }.getOrDefault(iso)

private fun money(amount: Double): String = String.format(Locale.getDefault(), "%,.2f", amount)
