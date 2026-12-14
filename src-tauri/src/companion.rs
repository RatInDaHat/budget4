//! The companion phone app's exchange through a shared folder (see docs/companion-sync.md).
//!
//! The desktop is the only writer of the budget. It reads each phone's inbox file, lists the new
//! entries as pending until you approve or reject them, and writes the snapshot, its heartbeat and
//! the acknowledgments the phones read back. Only complete lines count, so an entry still being
//! written by the sync tool is picked up on a later pass.

use std::collections::{BTreeSet, HashMap};
use std::fs;
use std::path::{Path, PathBuf};

use budget4_core::budget::{account_balances, register_rows};
use budget4_core::editor::TransactionInput;
use budget4_core::json::{Obj, ObjExt};
use budget4_core::store::Store;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::config::config_dir;
use crate::session::{Session, APP_VERSION};

/// Desktop heartbeat, so a phone can tell "running, nothing new" from "switched off".
const HEARTBEAT_MS: i64 = 5 * 60_000;
/// Snapshot at least this often while the budget is open.
const SNAPSHOT_MS: i64 = 15 * 60_000;
/// A changed budget is snapshotted this soon after the change, at most.
const SNAPSHOT_AFTER_CHANGE_MS: i64 = 60_000;
/// How much transaction history the snapshot keeps, in days. 0 means all of it.
pub const HISTORY_CHOICES: &[u32] = &[30, 60, 90, 120, 180, 365, 0];
const SCHEDULED_LIMIT: usize = 50;

/// One line of a phone's inbox file.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    pub id: String,
    #[serde(default)]
    pub created: String,
    pub account: String,
    pub date: String,
    pub amount: f64,
    #[serde(default)]
    pub payee: Option<String>,
    #[serde(default)]
    pub memo: Option<String>,
    #[serde(default)]
    pub category: Option<String>,
    /// Which phone sent it. Set from the file name, never trusted from the line.
    #[serde(default, skip_deserializing)]
    pub phone: String,
}

/// What the desktop keeps between runs, per budget, in the config folder (not in the shared folder).
#[derive(Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct State {
    /// Complete lines read so far, per phone.
    #[serde(default)]
    lines: HashMap<String, usize>,
    /// Ids received per phone (approved, rejected or still pending). Used for duplicates and acks.
    #[serde(default)]
    received: HashMap<String, Vec<String>>,
    /// Ids rejected per phone, listed in the acknowledgment so the phone drops them.
    #[serde(default)]
    rejected: HashMap<String, Vec<String>>,
    /// Ids approved per phone, listed in the acknowledgment so the phone can show what is still waiting.
    #[serde(default)]
    approved: HashMap<String, Vec<String>>,
    /// When each phone's file last brought new lines.
    #[serde(default)]
    received_at: HashMap<String, String>,
    #[serde(default)]
    pending: Vec<Entry>,
}

pub struct Companion {
    folder: PathBuf,
    history_days: u32,
    state_file: PathBuf,
    state: State,
    heartbeat_at: Option<String>,
    snapshot_at: Option<String>,
    last_heartbeat: i64,
    last_snapshot: i64,
    snapshot_rev: u64,
    /// The last acknowledgment written per phone (without its timestamp), so unchanged ones aren't rewritten.
    written_acks: HashMap<String, String>,
}

fn rfc3339(ms: i64) -> String {
    chrono::DateTime::from_timestamp_millis(ms).unwrap_or_default().to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
}

/// FNV-1a: a stable key for a budget folder's state file.
fn fnv(s: &str) -> u64 {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in s.bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(0x0100_0000_01b3);
    }
    h
}

/// Phone ids come from file names; only letters, digits and dashes are accepted.
fn valid_phone(id: &str) -> bool {
    !id.is_empty() && id.len() <= 64 && id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
}

fn valid_entry(e: &Entry) -> bool {
    !e.id.is_empty()
        && !e.account.is_empty()
        && chrono::NaiveDate::parse_from_str(&e.date, "%Y-%m-%d").is_ok()
        && e.amount.is_finite()
        && e.amount != 0.0
}

/// Writes through a temporary file so a reader never sees half a file.
fn write_atomic(path: &Path, text: &str) -> std::io::Result<()> {
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir)?;
    }
    let tmp = path.with_file_name(format!(".{}.tmp", path.file_name().and_then(|n| n.to_str()).unwrap_or("out")));
    fs::write(&tmp, text)?;
    fs::rename(&tmp, path)
}

impl Companion {
    /// `folder` is the shared folder; `budget_folder` keys the state kept for this budget on this machine.
    pub fn open(folder: &Path, budget_folder: &Path, history_days: u32) -> Companion {
        let key = budget_folder.display().to_string().to_lowercase().replace('/', "\\");
        let state_file = config_dir().join("companion").join(format!("{:016x}.json", fnv(&key)));
        let state = fs::read_to_string(&state_file).ok().and_then(|t| serde_json::from_str(&t).ok()).unwrap_or_default();
        Companion {
            folder: folder.to_path_buf(),
            history_days,
            state_file,
            state,
            heartbeat_at: None,
            snapshot_at: None,
            last_heartbeat: 0,
            last_snapshot: 0,
            snapshot_rev: u64::MAX,
            written_acks: HashMap::new(),
        }
    }

    fn save_state(&self) {
        if let Ok(text) = serde_json::to_string_pretty(&self.state) {
            if let Err(e) = write_atomic(&self.state_file, &text) {
                eprintln!("Couldn't save companion state: {e}");
            }
        }
    }

    /// Reads the inbox files and returns (phone, file text) for each valid one.
    fn read_inboxes(&self) -> Vec<(String, String)> {
        let Ok(dir) = fs::read_dir(self.folder.join("inbox")) else { return vec![] };
        let mut out = Vec::new();
        for f in dir.flatten() {
            let name = f.file_name().to_string_lossy().to_string();
            let Some(phone) = name.strip_suffix(".jsonl") else { continue };
            if !valid_phone(phone) {
                continue;
            }
            let text = fs::read_to_string(f.path()).unwrap_or_default();
            out.push((phone.to_string(), text));
        }
        out
    }

    /// Adds the new complete lines of one phone's inbox to the pending list.
    fn ingest(&mut self, phone: &str, text: &str, now: &str) -> usize {
        // Only lines ending in a newline are complete; the last line may still be being written.
        let complete: Vec<&str> = match text.rfind('\n') {
            Some(i) => text[..i].split('\n').collect(),
            None => vec![],
        };
        let start = self.state.lines.get(phone).copied().unwrap_or(0);
        if complete.len() <= start {
            return 0;
        }
        let mut added = 0;
        for line in &complete[start..] {
            let Ok(mut e) = serde_json::from_str::<Entry>(line.trim()) else { continue };
            if !valid_entry(&e) {
                continue;
            }
            e.phone = phone.to_string();
            let seen = self.state.received.get(phone).is_some_and(|ids| ids.contains(&e.id));
            if seen {
                continue;
            }
            self.state.received.entry(phone.to_string()).or_default().push(e.id.clone());
            self.state.pending.push(e);
            added += 1;
        }
        self.state.lines.insert(phone.to_string(), complete.len());
        self.state.received_at.insert(phone.to_string(), now.to_string());
        added
    }

    fn known_phones(&self) -> BTreeSet<String> {
        self.state.received.keys().chain(self.state.lines.keys()).cloned().collect()
    }

    fn write_acks(&mut self, now: &str) {
        for phone in self.known_phones() {
            let imported = self.state.received.get(&phone).cloned().unwrap_or_default();
            let rejected = self.state.rejected.get(&phone).cloned().unwrap_or_default();
            let approved = self.state.approved.get(&phone).cloned().unwrap_or_default();
            let last_line = self.state.lines.get(&phone).copied().unwrap_or(0);
            let key = json!({"importedIds": imported, "rejectedIds": rejected, "approvedIds": approved, "lastLine": last_line}).to_string();
            if self.written_acks.get(&phone) == Some(&key) {
                continue;
            }
            let body = json!({"v": 1, "updated": now, "importedIds": imported, "rejectedIds": rejected, "approvedIds": approved, "lastLine": last_line});
            let path = self.folder.join("acks").join(format!("{phone}.json"));
            if write_atomic(&path, &body.to_string()).is_ok() {
                self.written_acks.insert(phone, key);
            }
        }
    }

    /// One pass, run by the session's autosave loop. Returns true when new entries arrived.
    pub fn tick(&mut self, store: &Store, decimals: u32, now_ms: i64) -> bool {
        let now = rfc3339(now_ms);
        let mut arrived = false;
        for (phone, text) in self.read_inboxes() {
            arrived |= self.ingest(&phone, &text, &now) > 0;
        }
        if arrived {
            self.save_state();
        }
        self.write_acks(&now);

        if now_ms - self.last_heartbeat >= HEARTBEAT_MS || self.heartbeat_at.is_none() {
            let body = json!({"v": 1, "updated": now, "version": APP_VERSION});
            if write_atomic(&self.folder.join("status").join("desktop.json"), &body.to_string()).is_ok() {
                self.heartbeat_at = Some(now.clone());
                self.last_heartbeat = now_ms;
            }
        }

        let rev = store.revision;
        let due = now_ms - self.last_snapshot >= SNAPSHOT_MS;
        let changed = rev != self.snapshot_rev && now_ms - self.last_snapshot >= SNAPSHOT_AFTER_CHANGE_MS;
        if due || changed || self.snapshot_at.is_none() {
            let snap = build_snapshot(store, decimals, &now, self.history_days);
            if write_atomic(&self.folder.join("view").join("snapshot.json"), &snap.to_string()).is_ok() {
                self.snapshot_at = Some(now);
                self.last_snapshot = now_ms;
                self.snapshot_rev = rev;
            }
        }
        arrived
    }

    /// Changes how much history the snapshot keeps; the next pass rewrites it.
    pub fn set_history_days(&mut self, days: u32) {
        self.history_days = days;
        self.snapshot_rev = u64::MAX;
        self.last_snapshot = 0;
    }

    pub fn pending_entry(&self, id: &str) -> Option<Entry> {
        self.state.pending.iter().find(|p| p.id == id).cloned()
    }

    fn take_pending(&mut self, id: &str) -> Option<Entry> {
        let pos = self.state.pending.iter().position(|p| p.id == id)?;
        Some(self.state.pending.remove(pos))
    }

    pub fn pending_count(&self) -> usize {
        self.state.pending.len()
    }

    /// Takes an entry off the pending list once it has been added to the budget.
    pub fn approve(&mut self, id: &str, now_ms: i64) -> Result<(), String> {
        let e = self.take_pending(id).ok_or("That entry is no longer pending")?;
        self.state.approved.entry(e.phone.clone()).or_default().push(e.id.clone());
        self.save_state();
        self.write_acks(&rfc3339(now_ms));
        Ok(())
    }

    pub fn reject(&mut self, id: &str, now_ms: i64) -> Result<(), String> {
        let e = self.take_pending(id).ok_or("That entry is no longer pending")?;
        self.state.rejected.entry(e.phone.clone()).or_default().push(e.id.clone());
        self.save_state();
        self.write_acks(&rfc3339(now_ms));
        Ok(())
    }

    pub fn status(&self) -> Value {
        let phones: Vec<Value> = self
            .known_phones()
            .into_iter()
            .map(|p| {
                let seen = fs::read_to_string(self.folder.join("status").join(format!("{p}.json")))
                    .ok()
                    .and_then(|t| serde_json::from_str::<Value>(&t).ok())
                    .and_then(|v| v.get("updated").and_then(Value::as_str).map(str::to_string));
                json!({"id": p, "receivedAt": self.state.received_at.get(&p), "seenAt": seen})
            })
            .collect();
        json!({
            "folder": self.folder.display().to_string(),
            "historyDays": self.history_days,
            "snapshotAt": self.snapshot_at,
            "heartbeatAt": self.heartbeat_at,
            "phones": phones,
            "pending": self.state.pending,
        })
    }
}

/// `Master: Sub` for a category id, or None when the id isn't a category.
fn category_label(store: &Store, id: Option<&str>) -> Option<String> {
    let sub = store.get_opt(id).filter(|c| !c.tomb())?;
    let master = store.parent(sub.id()).and_then(|m| store.get(m));
    Some(match master.and_then(|m| m.str_of("name")) {
        Some(m) => format!("{m}: {}", sub.str_of("name").unwrap_or("")),
        None => sub.str_of("name").unwrap_or("").to_string(),
    })
}

/// What the phone reads: balances, recent and scheduled transactions, and the names it can suggest.
/// `history_days` limits the transactions to that many days back (0 for all).
pub fn build_snapshot(store: &Store, decimals: u32, generated: &str, history_days: u32) -> Value {
    let balances = account_balances(store, decimals);
    let mut accounts: Vec<&Obj> = store.collection("accounts").into_iter().filter(|a| !a.tomb() && !a.b("hidden")).collect();
    accounts.sort_by(|a, b| a.f("sortableIndex").total_cmp(&b.f("sortableIndex")));
    let accounts: Vec<Value> = accounts
        .iter()
        .map(|a| {
            let b = balances.get(a.id()).cloned().unwrap_or_default();
            json!({"id": a.id(), "name": a.str_of("accountName").unwrap_or(""), "onBudget": a.b("onBudget"), "balance": b.working, "clearedBalance": b.cleared})
        })
        .collect();

    let cutoff = (history_days > 0).then(|| {
        (chrono::Local::now().date_naive() - chrono::Duration::days(history_days as i64)).format("%Y-%m-%d").to_string()
    });
    let mut recent: Vec<(&Obj, f64)> = register_rows(store, None, decimals)
        .into_iter()
        .filter(|(t, _)| cutoff.as_ref().is_none_or(|c| t.str_of("date").unwrap_or("") >= c.as_str()))
        .collect();
    recent.sort_by(|a, b| b.0.str_of("date").cmp(&a.0.str_of("date")));
    let recent: Vec<Value> = recent
        .into_iter()
        .map(|(t, _)| {
            json!({
                "id": t.id(),
                "accountId": t.str_of("accountId"),
                "date": t.str_of("date"),
                "payee": store.get_opt(t.str_of("payeeId")).and_then(|p| p.str_of("name")).or(t.str_of("importedPayee")),
                "category": category_label(store, t.str_of("categoryId")),
                "memo": t.str_of("memo"),
                "amount": t.f("amount"),
                "accepted": t.get("accepted") != Some(&Value::Bool(false)),
            })
        })
        .collect();

    let mut scheduled: Vec<&Obj> = store.collection("scheduledTransactions").into_iter().filter(|s| !s.tomb()).collect();
    scheduled.sort_by(|a, b| a.str_of("date").cmp(&b.str_of("date")));
    let scheduled: Vec<Value> = scheduled
        .into_iter()
        .take(SCHEDULED_LIMIT)
        .map(|s| {
            json!({
                "id": s.id(),
                "accountId": s.str_of("accountId"),
                "date": s.str_of("date"),
                "payee": store.get_opt(s.str_of("payeeId")).and_then(|p| p.str_of("name")),
                "amount": s.f("amount"),
                "frequency": s.str_of("frequency").unwrap_or("Monthly"),
            })
        })
        .collect();

    let mut payees: Vec<String> = store
        .collection("payees")
        .into_iter()
        .filter(|p| !p.tomb() && p.is_null("targetAccountId"))
        .filter_map(|p| p.str_of("name").map(str::to_string))
        .filter(|n| !n.is_empty() && n != "Starting Balance")
        .collect();
    payees.sort();
    payees.dedup();

    let mut categories: Vec<String> = Vec::new();
    for m in store.collection("masterCategories").into_iter().filter(|m| !m.tomb() && m.get("deleteable") != Some(&Value::Bool(false))) {
        for s in store.children(m.id(), "subCategories").into_iter().filter(|s| !s.tomb()) {
            if let Some(label) = category_label(store, Some(s.id())) {
                categories.push(label);
            }
        }
    }
    categories.sort();

    json!({
        "v": 1,
        "generated": generated,
        "accounts": accounts,
        "recent": recent,
        "scheduled": scheduled,
        "payees": payees,
        "categories": categories,
    })
}

impl Session {
    /// Points the companion at a shared folder, or turns it off (None).
    pub fn set_companion_folder(&mut self, folder: Option<&str>, history_days: u32) {
        self.companion = folder.map(|f| Companion::open(Path::new(f), &self.pkg.folder, history_days));
    }

    pub fn companion_set_history(&mut self, days: u32) {
        if let Some(c) = self.companion.as_mut() {
            c.set_history_days(days);
        }
    }

    /// Size of the snapshot for each history choice, as it would be written now.
    pub fn companion_estimate(&self) -> Value {
        let generated = rfc3339(chrono::Utc::now().timestamp_millis());
        Value::Array(
            HISTORY_CHOICES
                .iter()
                .map(|&days| {
                    let snap = build_snapshot(&self.pkg.store, self.decimals, &generated, days);
                    let transactions = snap["recent"].as_array().map_or(0, Vec::len);
                    json!({"days": days, "transactions": transactions, "bytes": snap.to_string().len()})
                })
                .collect(),
        )
    }

    pub fn companion_status(&self) -> Value {
        match &self.companion {
            Some(c) => c.status(),
            None => json!({"folder": null, "historyDays": null, "snapshotAt": null, "heartbeatAt": null, "phones": [], "pending": []}),
        }
    }

    /// Adds a pending phone entry to the budget as an approved transaction.
    pub fn companion_approve(&mut self, id: &str, category: Option<String>) -> Result<String, String> {
        let c = self.companion.as_ref().ok_or("No companion folder is set")?;
        let entry = c.pending_entry(id).ok_or("That entry is no longer pending")?;
        if self.pkg.store.live(Some(&entry.account)).is_none() {
            return Err("That account isn't in the budget any more".into());
        }
        let input = TransactionInput {
            account_id: entry.account.clone(),
            date: entry.date.clone(),
            amount: entry.amount,
            payee_name: entry.payee.clone().filter(|p| !p.trim().is_empty()),
            memo: entry.memo.clone().filter(|m| !m.trim().is_empty()),
            category_id: category.or_else(|| entry.category.clone()),
            cleared: Some("Uncleared".into()),
            accepted: Some(true),
            ..Default::default()
        };
        let new_id = self.editor().save_transaction(&input).map_err(|e| e.to_string())?;
        let now = chrono::Utc::now().timestamp_millis();
        if let Some(c) = self.companion.as_mut() {
            c.approve(id, now)?;
        }
        Ok(new_id)
    }

    pub fn companion_reject(&mut self, id: &str) -> Result<(), String> {
        let now = chrono::Utc::now().timestamp_millis();
        self.companion.as_mut().ok_or("No companion folder is set")?.reject(id, now)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_companion(name: &str) -> Companion {
        let dir = std::env::temp_dir().join(format!("budget4-companion-test-{name}-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&dir).unwrap();
        let budget = dir.join("budget");
        Companion::open(&dir, &budget, 90)
    }

    fn line(id: &str) -> String {
        format!("{{\"v\":1,\"id\":\"{id}\",\"account\":\"acct\",\"date\":\"2026-12-08\",\"amount\":-4.5,\"payee\":\"Shop\"}}\n")
    }

    #[test]
    fn ingest_skips_duplicates_and_partial_last_line() {
        let mut c = temp_companion("ingest");
        let text = format!("{}{}{}{}", line("A"), line("A"), line("B"), "{\"id\":\"C\"");
        assert_eq!(c.ingest("phone1", &text, "now"), 2);
        let ids: Vec<&str> = c.state.pending.iter().map(|e| e.id.as_str()).collect();
        assert_eq!(ids, vec!["A", "B"]);
        // The partial line completes later and is read then; earlier lines aren't read again.
        let text2 = format!("{text}, \"account\":\"acct\",\"date\":\"2026-12-08\",\"amount\":-1}}\n");
        assert_eq!(c.ingest("phone1", &text2, "later"), 1);
        assert_eq!(c.state.pending.len(), 3);
        assert_eq!(c.state.pending[2].phone, "phone1");
    }

    #[test]
    fn rejected_entries_are_not_added_again() {
        let mut c = temp_companion("reject");
        c.ingest("phone1", &line("A"), "now");
        c.reject("A", 0).unwrap();
        assert!(c.pending_entry("A").is_none());
        assert_eq!(c.state.rejected.get("phone1").unwrap(), &vec!["A".to_string()]);
        // The phone repeats the entry: it stays out, and no new pending entry appears.
        let text = format!("{}{}", line("A"), line("A"));
        assert_eq!(c.ingest("phone1", &text, "now"), 0);
        assert!(c.state.pending.is_empty());
    }

    #[test]
    fn acknowledgment_lists_received_rejected_and_approved_ids() {
        let mut c = temp_companion("ack");
        let dir = c.folder.clone();
        c.ingest("phone1", &format!("{}{}{}", line("A"), line("B"), line("C")), "now");
        c.approve("A", 0).unwrap();
        c.reject("B", 0).unwrap();
        let ack: Value = serde_json::from_str(&fs::read_to_string(dir.join("acks").join("phone1.json")).unwrap()).unwrap();
        assert_eq!(ack["importedIds"], json!(["A", "B", "C"]));
        assert_eq!(ack["approvedIds"], json!(["A"]));
        assert_eq!(ack["rejectedIds"], json!(["B"]));
        assert_eq!(ack["lastLine"], json!(3));
    }

    #[test]
    fn rejects_bad_phone_names_and_bad_entries() {
        assert!(!valid_phone("../x"));
        assert!(valid_phone("9f3c-41aa"));
        let bad = Entry { id: "x".into(), created: String::new(), account: "a".into(), date: "2026-02-31".into(), amount: 1.0, payee: None, memo: None, category: None, phone: String::new() };
        assert!(!valid_entry(&bad));
    }
}
