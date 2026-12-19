import { useCallback, useEffect, useState } from 'react';
import type { SessionInfo } from '@shared/api-contracts/api-v1';
import { ApiError, fetchSessions, revokeAllSessions } from '../api';
import { Card } from './Card';

/**
 * Paired-browsers card: lists the phone's active sessions and offers
 * emergency revocation. Shown on the Overview page (the phone app has
 * the same list and the same control, so a lost laptop can be cut off
 * from the phone itself).
 */
export function SessionsCard({ onSignedOut }: { onSignedOut: () => void }) {
  const [sessions, setSessions] = useState<SessionInfo[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [confirming, setConfirming] = useState(false);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    try {
      const res = await fetchSessions();
      setSessions(res.sessions);
      setError(null);
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onSignedOut();
        return;
      }
      setError(err instanceof Error ? err.message : 'Could not load sessions');
    }
  }, [onSignedOut]);

  useEffect(() => {
    void load();
  }, [load]);

  function formatDate(millis: number): string {
    return new Date(millis).toLocaleDateString(undefined, {
      day: 'numeric',
      month: 'short',
      year: 'numeric',
    });
  }

  function formatAgo(millis: number): string {
    const seconds = Math.max(0, Math.floor((Date.now() - millis) / 1000));
    if (seconds < 60) return `${seconds}s ago`;
    if (seconds < 3600) return `${Math.floor(seconds / 60)}m ago`;
    if (seconds < 86400) return `${Math.floor(seconds / 3600)}h ago`;
    return `${Math.floor(seconds / 86400)}d ago`;
  }

  return (
    <Card title="Sessions">
      {sessions === null && !error && (
        <p className="py-2 text-sm text-phantom-muted">Loading sessions…</p>
      )}
      {error && (
        <div>
          <p className="text-sm text-phantom-danger">{error}</p>
          <button
            type="button"
            onClick={() => void load()}
            className="mt-2 text-sm font-medium text-phantom-accent hover:underline"
          >
            Retry
          </button>
        </div>
      )}
      {sessions !== null && sessions.length === 0 && (
        <p className="py-2 text-sm text-phantom-muted">
          No active sessions — this browser’s session may have just expired.
        </p>
      )}
      {sessions !== null && sessions.length > 0 && (
        <ul className="space-y-3">
          {sessions.map((session) => (
            <li
              key={session.id}
              className="border-b border-phantom-border/60 pb-3 last:border-b-0 last:pb-0"
            >
              <p className="text-sm font-medium text-phantom-text">
                {session.clientLabel}{' '}
                {session.isCurrent && (
                  <span className="ml-1 rounded-full bg-phantom-accent/20 px-2 py-0.5 text-xs font-semibold text-phantom-accent">
                    This browser
                  </span>
                )}
              </p>
              <p className="mt-0.5 text-xs text-phantom-muted">
                Paired {formatDate(session.createdAt)} · Last seen{' '}
                {formatAgo(session.lastSeenAt)} · Expires {formatDate(session.expiresAt)}
              </p>
              <p className="mt-0.5 text-xs text-phantom-muted">
                {session.createdVia === 'backup_code'
                  ? 'Signed in with a backup code'
                  : session.createdVia === 'login'
                    ? 'Signed in with password'
                    : 'Paired from the phone'}
                {session.createdFromIp ? ` · From ${session.createdFromIp}` : ''}
              </p>
              {session.isCurrent && session.createdVia === 'backup_code' && (
                <p className="mt-2 rounded-md border border-amber-400/40 bg-amber-400/10 px-3 py-1.5 text-xs text-amber-200">
                  This browser signed in with a single-use backup code. If
                  that wasn’t you, revoke all sessions below and reset your
                  2FA in the phone app.
                </p>
              )}
            </li>
          ))}
        </ul>
      )}
      {sessions !== null && sessions.length > 0 && !confirming && (
        <button
          type="button"
          onClick={() => setConfirming(true)}
          className="mt-4 rounded-lg border border-phantom-danger/50 px-4 py-2 text-sm font-medium text-phantom-danger transition hover:bg-phantom-danger/10"
        >
          Revoke all sessions
        </button>
      )}
      {confirming && (
        <div className="mt-4 rounded-lg border border-phantom-danger/40 bg-phantom-danger/10 p-4">
          <p className="text-sm text-phantom-text">
            Revoke every session? All browsers — including this one — will be
            signed out and must log in or pair again.
          </p>
          <div className="mt-3 flex gap-3">
            <button
              type="button"
              disabled={busy}
              onClick={async () => {
                setBusy(true);
                try {
                  await revokeAllSessions();
                } catch {
                  // Even if the call failed, the safest move is to drop
                  // the local token and re-pair.
                }
                onSignedOut();
              }}
              className="rounded-lg bg-phantom-danger px-4 py-2 text-sm font-semibold text-phantom-bg transition hover:brightness-110 disabled:opacity-40"
            >
              {busy ? 'Revoking…' : 'Revoke all'}
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => setConfirming(false)}
              className="rounded-lg border border-phantom-border px-4 py-2 text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
            >
              Cancel
            </button>
          </div>
        </div>
      )}
    </Card>
  );
}
