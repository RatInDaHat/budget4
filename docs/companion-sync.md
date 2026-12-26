# Companion app: quick entry and read-only view (design)

Status: desktop side built (companion.rs, Phone dialog), including `approvedIds` in the acknowledgment. Android app in `android/`: builds and unit tests pass, but it is **untested on a device**.

## Goals

1. **Quick entry on Android.** Add a transaction on the phone. The desktop picks it up and it appears as a pending entry, to approve there.
2. **Read-only view on Android.** See balances, recent transactions and upcoming scheduled items as of the desktop's last update.
3. **Sync without Dropbox and without a server we run.** Transport is [Syncthing](https://syncthing.net), folder sync between the desktop and the phone.
4. **The desktop stays the only writer of the budget.** The phone never touches the YNAB 4 budget folder.

## Non-goals (first version)

- Editing or deleting existing transactions from the phone.
- Writing the budget file on the phone, or any Android copy of `budget4-core`.
- Live updates. Changes move in batches, when both devices are online.
- Phone-side reconciliation, reports or budgeting.

## Architecture

```
Phone (Android app)                      Desktop (Budget4)
  writes  inbox/<phone>.jsonl  ─────►  reads inbox files, lists pending entries
  reads   view/snapshot.json   ◄─────  writes view/snapshot.json (periodic + on change)
  reads   status/desktop.json  ◄─────  writes status/desktop.json (heartbeat)
  reads   inbox acks           ◄─────  writes acks/<phone>.json (what was imported)
```

All files live in one Syncthing folder, shared between the desktop and each phone. Each writer owns its own files, so two devices never write the same file and there are no conflicts to resolve.

Folder layout (relative to the Syncthing folder root):

```
budget4-companion/
  inbox/<phone-id>.jsonl      one per phone, append-only
  acks/<phone-id>.json        written by desktop, one per phone
  view/snapshot.json          written by desktop only
  status/desktop.json         written by desktop only (heartbeat)
  status/<phone-id>.json      written by phone only (last-seen time)
```

`<phone-id>` is a random ID generated on the phone at pairing time.

## File formats

### Inbox entry (`inbox/<phone-id>.jsonl`, one JSON object per line)

```json
{"v":1,"id":"5f0c…","created":"2026-12-08T14:03:11Z","account":"<account-id>","date":"2026-12-08","amount":-12.34,"payee":"Coffee shop","memo":"","category":null}
```

- `id`: UUID v4 made on the phone. Lets the desktop skip entries it has already imported, so a re-sync can't add a duplicate.
- `account`: the desktop's account ID, chosen on the phone from the snapshot's account list.
- `amount`: negative for money out, positive for money in.
- `payee`: free text. The desktop matches it to a payee the same way the register does, and applies rename rules.
- `category`: optional. Null means the desktop asks for one at approval, as it does for new entries.
- Lines are only ever appended. If the phone rewrites a line, the desktop treats it as a new entry only if the `id` is new.

### Acknowledgment (`acks/<phone-id>.json`)

```json
{"v":1,"updated":"2026-12-08T14:10:02Z","importedIds":["5f0c…"],"rejectedIds":[],"lastLine":42}
```

The phone uses this to show which entries reached the desktop and which are still waiting to be approved. Rejected entries are listed in `rejectedIds`; the phone drops them from its waiting list without a message.

### Snapshot (`view/snapshot.json`)

```json
{"v":1,"generated":"2026-12-08T14:05:00Z","accounts":[{"id":"…","name":"Checking","balance":1234.56,"clearedBalance":1200.00}],"recent":[…],"scheduled":[…]}
```

- Written when the budget changes, and at least every 15 minutes while the desktop is open.
- Includes what the phone needs to show, plus the payee and category names so the phone can offer autocomplete. No notes, no payee rules, no budget settings.
- Transactions are limited to a history window set on the desktop: 30, 60, 90 (default), 120, 180 or 365 days, or everything. The Phone dialog shows the estimated size of each choice. The payee and category lists don't shrink with the window, so they are most of a short snapshot.

### Heartbeat (`status/desktop.json`)

```json
{"v":1,"updated":"2026-12-08T14:15:00Z","version":"0.2.6"}
```

Written every five minutes while the desktop is open. Lets the phone tell "desktop is running, nothing changed" from "desktop is off."

## Desktop behavior

- On start, and every few minutes while open:
  1. Read each `inbox/<phone-id>.jsonl`, skipping `id`s already imported.
  2. Add each new entry to a **pending** list. Pending entries are not in the budget yet.
  3. Write `acks/<phone-id>.json`.
  4. Write `view/snapshot.json` if anything changed since the last write, and at least every 15 minutes.
  5. Write `status/desktop.json`.
- Pending entries appear in the Phone dialog, opened from the sidebar footer ("Phone (N)", N being the count waiting). Approving one creates a normal transaction, the same as the entry row does. Rejecting one drops it silently. Its ID goes into `rejectedIds` in that phone's acknowledgment.
- **Last sync** line, shown in the status area:
  - Phone entries last received, per phone
  - Snapshot last sent
  - Each phone's last-seen time, from `status/<phone-id>.json`
  - Count of pending entries
- The desktop keeps its own state for each budget (received IDs, pending entries, rejected IDs) in its config folder, not in the shared folder, so it survives restarts.

## Phone behavior

- **Add entry:** a form with date, amount, payee, memo, account. Saved to the inbox file immediately. It works offline; Syncthing sends it when the desktop is reachable.
- **Status line:**
  - "Up to date, as of 10:42": the snapshot is less than six hours old.
  - Amber warning: the snapshot is older than six hours. The threshold is six hours, adjustable in settings.
  - "Desktop not seen since …": the heartbeat is older than six hours.
- **Waiting entries:** entries not yet in the desktop's acks show as "waiting to reach the desktop." Entries in acks but not yet approved show as "received, waiting for approval."
- Read-only screens: accounts with balances, recent transactions, upcoming scheduled items. Everything is taken from `snapshot.json`.

## Staleness rule

- A snapshot or heartbeat is **stale** when its `generated` or `updated` time is more than six hours old, measured on the phone's clock.
- Clock skew matters. The phone compares times written by the desktop with its own clock, so the UI shows "as of" times, not just "x minutes ago," and it's stated in the docs that the check depends on both clocks being roughly right.

## Security and privacy

- Syncthing encrypts traffic between devices. Pairing uses device IDs that are confirmed on both sides.
- Files at rest are plain JSON in the Syncthing folder on each device. Anyone with access to a device can read them, the same as the budget itself. Phones should use a screen lock.
- Syncthing's public relays only pass encrypted data. Relays can be turned off, or a private relay used, in Syncthing's settings.
- The phone app asks for nothing beyond file access to its Syncthing folder and network access for the app itself.
- Entries and snapshots never leave the Syncthing folder. Nothing is sent to a server we run.

## Testing plan

- Core: unit tests for inbox parsing (bad lines skipped, duplicates ignored), ack and snapshot writing, and the staleness calculation.
- Desktop: a scratch budget with a fake inbox folder, checking pending entries, approval, rejection and restart.
- Phone: built against sample files first, then with a real Syncthing pair on two networks (home Wi-Fi and mobile data).

## Decisions

- **Autocomplete:** the snapshot includes payee and category names (see Snapshot above).
- **Rejected entries:** they disappear from the phone without a reason. The ID is listed in `rejectedIds` so the phone can clear it from its waiting list.
- **Android stack:** native Kotlin with Jetpack Compose. The phone app doesn't share code with the desktop; the file formats above are the contract between them.

## Android app (`android/`)

- Kotlin with Jetpack Compose, minSdk 26. Builds with the Gradle wrapper; unit tests cover the file formats, the waiting/received split, amount and date checks, and the six-hour rule.
- The shared folder is picked with the system file picker and kept through the Storage Access Framework, so the app never needs broad file permissions.
- The phone writes only its inbox file (`inbox/<phone>.jsonl`, appended one line per entry) and its status file (`status/<phone>.json`, when opened).
- The acknowledgment has `approvedIds` as well as `importedIds` and `rejectedIds`. The phone shows entries that are received but not approved as "waiting for approval", and drops approved and rejected ones from its list.
- **Untested on a device.** The app has only been built and unit-tested. Nothing has been run on a phone or emulator: the Storage Access Framework writes, the screens, and the status card all still need checking.
