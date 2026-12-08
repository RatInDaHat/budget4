import { useMemo, useState } from 'react';
import type { TxnDTO } from '../api.ts';
import { formatDate, plain } from '../format.ts';
import { useApp } from '../state.tsx';
import { Modal } from './Modal.tsx';

function signed(n: number): string {
  return (n < 0 ? '-' : '') + plain(Math.abs(n));
}

/**
 * Pairs an imported bank line with one of your own entries you pick, for a match the import
 * missed or one you noticed later. Either side may already be approved.
 */
export function MatchDialog({
  bank,
  candidates,
  onClose,
  onMatch,
}: {
  bank: TxnDTO;
  /** Your entries in the bank line's account that aren't matched or imported. */
  candidates: TxnDTO[];
  onClose: () => void;
  onMatch: (userId: string) => Promise<unknown>;
}) {
  const { lookups } = useApp();
  const [query, setQuery] = useState('');
  const [picked, setPicked] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const bankPayee = lookups.payeeLabel(bank.payeeId) || bank.importedPayee || '';

  // Closest first: same amount, then nearest date.
  const list = useMemo(() => {
    const q = query.trim().toLowerCase();
    const gap = (t: TxnDTO) => Math.abs(new Date(t.date).getTime() - new Date(bank.date).getTime());
    return candidates
      .filter((t) => !q || `${lookups.payeeLabel(t.payeeId)} ${t.memo ?? ''} ${t.date}`.toLowerCase().includes(q))
      .sort((a, b) => {
        const sa = Math.abs(a.amount - bank.amount) < 0.005 ? 0 : 1;
        const sb = Math.abs(b.amount - bank.amount) < 0.005 ? 0 : 1;
        return sa - sb || gap(a) - gap(b);
      });
  }, [candidates, query, bank, lookups]);

  const confirm = async () => {
    if (!picked) return;
    setBusy(true);
    try {
      await onMatch(picked);
      onClose();
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal title="Match a bank transaction" onClose={onClose} wide>
      <p className="muted small">
        Bank: {formatDate(bank.date)} · {bankPayee || '(no payee)'} · <span className="num">{signed(bank.amount)}</span>
        {bank.memo ? ` · ${bank.memo}` : ''}
      </p>
      <input
        className="match-filter"
        placeholder="Filter your entries by payee, memo or date"
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        aria-label="Filter your entries"
      />
      {list.length === 0 ? (
        <p className="muted">{candidates.length === 0 ? 'No entries of yours in this account to match.' : 'Nothing matches that filter.'}</p>
      ) : (
        <ul className="match-list" role="listbox" aria-label="Your entries">
          {list.map((t) => {
            const payee = lookups.payeeLabel(t.payeeId) || t.memo || '(no payee)';
            const differs = Math.abs(t.amount - bank.amount) >= 0.005;
            return (
              <li key={t.id}>
                <button
                  className={`match-option ${picked === t.id ? 'picked' : ''}`}
                  onClick={() => setPicked(t.id)}
                  aria-pressed={picked === t.id}
                >
                  <span>{formatDate(t.date)}</span>
                  <span className="ellipsis">{payee}</span>
                  <span className="num">{signed(t.amount)}</span>
                  <span className="muted small">
                    {t.accepted ? 'Approved' : 'Not approved'}
                    {differs ? ' · different amount' : ''}
                  </span>
                </button>
              </li>
            );
          })}
        </ul>
      )}
      <div className="modal-actions">
        <button onClick={onClose}>Cancel</button>
        <button className="primary" disabled={!picked || busy} onClick={() => void confirm()}>
          Match
        </button>
      </div>
    </Modal>
  );
}
