import { useEffect, useState } from 'react';
import { api, pickFolder, type CompanionEntry, type CompanionStatus } from '../api.ts';
import { formatDate, money, relativeTime } from '../format.ts';
import { useApp } from '../state.tsx';
import { Modal } from './Modal.tsx';
import { useCategoryOptions } from './TxnEditor.tsx';

/** About how big a file is, for the history choices. */
function size(bytes: number): string {
  return bytes >= 1_000_000 ? `${(bytes / 1_000_000).toFixed(1)} MB` : `${Math.round(bytes / 1000)} KB`;
}

/** "5 minutes ago" for a timestamp the desktop or a phone wrote, or "never". */
function ago(iso: string | null): string {
  return iso ? relativeTime(Date.parse(iso)) : 'never';
}

/**
 * The phone companion: the shared folder, when each device last exchanged files, and the entries
 * phones sent that wait for approval. Approved entries become transactions; rejected ones are
 * dropped (the phone is told, without a reason).
 */
export function CompanionDialog({ onClose }: { onClose: () => void }) {
  const { lookups, run, version } = useApp();
  const [status, setStatus] = useState<CompanionStatus | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [picks, setPicks] = useState<Record<string, string>>({});
  const [estimates, setEstimates] = useState<{ days: number; transactions: number; bytes: number }[]>([]);
  const categories = useCategoryOptions(null);

  useEffect(() => {
    let live = true;
    api
      .companion()
      .then((s) => live && (setStatus(s), setError(null)))
      .catch((e) => live && setError((e as Error).message));
    return () => {
      live = false;
    };
  }, [version]);

  // Sizes for each history choice, refreshed as the budget changes.
  useEffect(() => {
    let live = true;
    api
      .companionEstimate()
      .then((e) => live && setEstimates(e))
      .catch(() => {});
    return () => {
      live = false;
    };
  }, [version]);

  const choose = async () => {
    const folder = await pickFolder('Choose the folder Syncthing shares with your phone');
    if (folder) await run(() => api.companionFolder(folder));
  };

  const approve = (e: CompanionEntry) => run(() => api.companionApprove(e.id, picks[e.id] || null));
  const reject = (e: CompanionEntry) => run(() => api.companionReject(e.id));

  return (
    <Modal title="Phone entries" onClose={onClose} wide>
      {error && <p className="error small">{error}</p>}
      {!status ? null : (
        <>
          <section className="companion-status">
            {status.folder ? (
              <>
                <p className="small">
                  Shared folder: <span className="muted">{status.folder}</span>{' '}
                  <button className="link small" onClick={() => void choose()}>
                    Change…
                  </button>{' '}
                  <button className="link small" onClick={() => void run(() => api.companionFolder(null))}>
                    Turn off
                  </button>
                </p>
                <p className="small">
                  Keep transactions from{' '}
                  <select
                    value={status.historyDays ?? 90}
                    onChange={(ev) => void run(() => api.companionHistory(Number(ev.target.value)))}
                    aria-label="History kept for the phone"
                  >
                    {(estimates.length ? estimates : [{ days: status.historyDays ?? 90, transactions: 0, bytes: 0 }]).map((h) => (
                      <option key={h.days} value={h.days}>
                        {h.days === 0 ? 'everything' : `the last ${h.days} days`}
                        {h.bytes ? ` (about ${size(h.bytes)}, ${h.transactions} transactions)` : ''}
                      </option>
                    ))}
                  </select>
                </p>
                <p className="small">Budget4 last updated {ago(status.heartbeatAt)} · snapshot sent {ago(status.snapshotAt)}</p>
                {status.phones.length === 0 ? (
                  <p className="muted small">No phone has sent anything yet.</p>
                ) : (
                  <ul className="companion-phones small">
                    {status.phones.map((p) => (
                      <li key={p.id}>
                        Phone {p.id}: entries received {ago(p.receivedAt)} · phone last seen {ago(p.seenAt)}
                      </li>
                    ))}
                  </ul>
                )}
              </>
            ) : (
              <>
                <p>Quick entry from an Android phone syncs through a folder that Syncthing shares between your devices.</p>
                <p className="muted small">Choose the folder Syncthing shares with the phone. Budget4 reads entries from it and writes the budget summary back.</p>
                <button className="primary" onClick={() => void choose()}>
                  Choose folder…
                </button>
              </>
            )}
          </section>

          {status.folder && (
            <section>
              <h4>Waiting for approval ({status.pending.length})</h4>
              {status.pending.length === 0 ? (
                <p className="muted">Nothing waiting.</p>
              ) : (
                <ul className="companion-pending">
                  {status.pending.map((e) => (
                    <li key={e.id} className="companion-entry">
                      <span>{formatDate(e.date)}</span>
                      <span className="ellipsis">
                        {e.payee || '(no payee)'}
                        {e.memo ? ` · ${e.memo}` : ''}
                        <span className="muted small"> · {lookups.accounts.get(e.account)?.name ?? 'Unknown account'}</span>
                      </span>
                      <span className="num">{money(e.amount)}</span>
                      <select value={picks[e.id] ?? ''} onChange={(ev) => setPicks({ ...picks, [e.id]: ev.target.value })} aria-label="Category">
                        <option value="">No category yet</option>
                        {categories.map((c) => (
                          <option key={c.id} value={c.id}>
                            {c.group ? `${c.group}: ` : ''}
                            {c.label}
                          </option>
                        ))}
                      </select>
                      <button className="small primary" onClick={() => void approve(e)}>
                        Approve
                      </button>
                      <button className="small" onClick={() => void reject(e)}>
                        Reject
                      </button>
                    </li>
                  ))}
                </ul>
              )}
            </section>
          )}
        </>
      )}
    </Modal>
  );
}
