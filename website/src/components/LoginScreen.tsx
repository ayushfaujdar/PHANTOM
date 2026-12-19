import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ApiError,
  fetchLoginStatus,
  fetchPairingStatus,
  login,
  requestPairing,
  storeToken,
} from '../api';

/**
 * Login screen, shown when this browser has no valid session.
 *
 * Two ways in (Phase 5):
 * - Password login (primary): the password set in the phone app, plus
 *   a 6-digit authenticator code — or a backup code — when 2FA is on.
 *   No phone approval is needed; this is the remote path.
 * - Pairing (alternate): the phone app shows a QR code and a 6-digit
 *   code; the pairing only completes when the phone owner approves it.
 *   This is the local path, and the fallback when no password is set.
 *
 * On mount the screen asks the phone what is set up, so it shows the
 * password form only when a password exists and the authenticator
 * field only when 2FA is on.
 */
export function LoginScreen({ onPaired }: { onPaired: () => void }) {
  const [mode, setMode] = useState<'login' | 'pair'>('login');
  const [status, setStatus] = useState<
    | { kind: 'loading' }
    | { kind: 'failed'; message: string }
    | { kind: 'ready'; passwordSet: boolean; totpEnabled: boolean }
  >({ kind: 'loading' });

  // --- Password login state ---
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [totp, setTotp] = useState('');
  const [loginError, setLoginError] = useState<string | null>(null);
  const [loginBusy, setLoginBusy] = useState(false);

  // --- Pairing state ---
  const [code, setCode] = useState('');
  const [phase, setPhase] = useState<'entry' | 'waiting'>('entry');
  const [pairError, setPairError] = useState<string | null>(null);
  const [pairBusy, setPairBusy] = useState(false);
  const autoSubmitted = useRef(false);
  const cancelled = useRef(false);

  const loadStatus = useCallback(async () => {
    setStatus({ kind: 'loading' });
    try {
      const res = await fetchLoginStatus();
      setStatus({
        kind: 'ready',
        passwordSet: res.passwordSet,
        totpEnabled: res.totpEnabled,
      });
    } catch (err) {
      setStatus({
        kind: 'failed',
        message:
          err instanceof Error ? err.message : 'Could not reach your phone',
      });
    }
  }, []);

  useEffect(() => {
    void loadStatus();
    return () => {
      cancelled.current = true;
    };
  }, [loadStatus]);

  const submitLogin = useCallback(
    async (event: React.FormEvent) => {
      event.preventDefault();
      if (loginBusy) return;
      setLoginBusy(true);
      setLoginError(null);
      try {
        const res = await login(password, totp.trim() || undefined);
        storeToken(res.token);
        onPaired();
      } catch (err) {
        if (err instanceof ApiError && err.status === 401) {
          // Deliberately generic: the server never says whether the
          // password or the code was wrong.
          setLoginError('Invalid password or code — check both and try again.');
        } else if (err instanceof ApiError && err.status === 403) {
          setStatus({ kind: 'ready', passwordSet: false, totpEnabled: false });
          setLoginError(null);
        } else if (err instanceof ApiError && err.status === 429) {
          setLoginError(err.message);
        } else {
          setLoginError(
            'Can’t reach your phone. Is the PHANTOM server running?',
          );
        }
      } finally {
        setLoginBusy(false);
      }
    },
    [loginBusy, password, totp, onPaired],
  );

  const submitPairing = useCallback(
    async (codeToSubmit: string) => {
      cancelled.current = false;
      setPairBusy(true);
      setPairError(null);
      try {
        const pair = await requestPairing(codeToSubmit);
        setPhase('waiting');
        setPairBusy(false);
        // Poll until the phone owner approves or denies, or it expires.
        for (;;) {
          await new Promise((resolve) => setTimeout(resolve, 2000));
          if (cancelled.current) return;
          let pairStatus;
          try {
            pairStatus = await fetchPairingStatus(pair.pairingId);
          } catch (err) {
            if (err instanceof ApiError && err.status === 404) {
              setPairError(
                'That pairing request is gone — it may have expired. ' +
                  'Generate a new code on your phone.',
              );
            } else {
              setPairError(
                'Lost contact with your phone while waiting. Check the ' +
                  'server is still running and try again.',
              );
            }
            setPhase('entry');
            return;
          }
          if (pairStatus.status === 'approved' && pairStatus.token) {
            storeToken(pairStatus.token);
            onPaired();
            return;
          }
          if (pairStatus.status === 'denied') {
            setPairError('Pairing was denied on your phone.');
            setPhase('entry');
            return;
          }
          if (pairStatus.status === 'expired') {
            setPairError(
              'That code expired before it was approved. Generate a new ' +
                'one on your phone.',
            );
            setPhase('entry');
            return;
          }
          // pending_approval: keep polling.
        }
      } catch (err) {
        if (err instanceof ApiError && err.status === 401) {
          setPairError(
            'That code didn’t work — check the 6 digits shown on your ' +
              'phone and try again.',
          );
        } else if (err instanceof ApiError && err.status === 429) {
          setPairError('Too many failed attempts — wait a few minutes, then try again.');
        } else {
          setPairError(
            'Can’t reach your phone. Is the PHANTOM server running?',
          );
        }
        setPhase('entry');
      } finally {
        setPairBusy(false);
      }
    },
    [onPaired],
  );

  // A QR-code scan lands here with ?pair=123456: switch to pairing,
  // pre-fill and submit once.
  useEffect(() => {
    if (autoSubmitted.current) return;
    const pair = new URLSearchParams(window.location.search).get('pair');
    if (pair && /^[0-9]{6}$/.test(pair)) {
      autoSubmitted.current = true;
      setMode('pair');
      setCode(pair);
      // Strip the code from the URL so a refresh doesn't resubmit it.
      window.history.replaceState({}, '', window.location.pathname);
      void submitPairing(pair);
    }
  }, [submitPairing]);

  const codeValid = /^[0-9]{6}$/.test(code);
  const totpEnabled = status.kind === 'ready' && status.totpEnabled;
  const passwordSet = status.kind === 'ready' && status.passwordSet;

  return (
    <div className="mx-auto max-w-lg rounded-2xl border border-phantom-border bg-white/[0.03] p-6 backdrop-blur-md">
      {status.kind === 'loading' && (
        <div className="py-8 text-center">
          <div className="mx-auto h-10 w-10 animate-spin rounded-full border-2 border-phantom-border border-t-phantom-accent" />
          <p className="mt-4 text-sm text-phantom-muted">Checking login setup…</p>
        </div>
      )}

      {status.kind === 'failed' && (
        <>
          <p className="text-lg font-semibold text-phantom-text">Can’t reach your phone</p>
          <p className="mt-2 text-sm text-phantom-muted">{status.message}</p>
          <button
            type="button"
            onClick={() => void loadStatus()}
            className="mt-4 w-full rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110"
          >
            Retry
          </button>
        </>
      )}

      {status.kind === 'ready' && mode === 'login' && !passwordSet && (
        <>
          <p className="text-lg font-semibold text-phantom-text">Remote login isn’t set up yet</p>
          <p className="mt-2 text-sm text-phantom-muted">
            No login password exists on your phone yet, so password login
            can’t work. Set one in the PHANTOM app on your phone, under
            Remote login — you can also turn on the authenticator second
            factor there.
          </p>
          <button
            type="button"
            onClick={() => void loadStatus()}
            className="mt-4 w-full rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110"
          >
            I’ve set a password — check again
          </button>
          <button
            type="button"
            onClick={() => setMode('pair')}
            className="mt-3 w-full rounded-lg border border-phantom-border px-5 py-2.5 text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
          >
            Pair this browser instead
          </button>
        </>
      )}

      {status.kind === 'ready' && mode === 'login' && passwordSet && (
        <>
          <p className="text-lg font-semibold text-phantom-text">Log in to PHANTOM</p>
          <p className="mt-2 text-sm text-phantom-muted">
            Your password{totpEnabled ? ' and authenticator code' : ''} sign
            this browser in for 30 days. No approval on the phone is needed.
          </p>

          <form className="mt-6 space-y-4" onSubmit={(event) => void submitLogin(event)}>
            <div>
              <label
                htmlFor="login-password"
                className="mb-1.5 block text-sm font-medium text-phantom-text"
              >
                Password
              </label>
              <div className="relative">
                <input
                  id="login-password"
                  type={showPassword ? 'text' : 'password'}
                  autoComplete="current-password"
                  value={password}
                  onChange={(event) => setPassword(event.target.value)}
                  placeholder="Your login password"
                  className="w-full rounded-lg border border-phantom-border bg-phantom-bg px-4 py-3 text-phantom-text outline-none placeholder:text-phantom-muted/40 focus:border-phantom-accent"
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((v) => !v)}
                  className="absolute inset-y-0 right-0 px-3 text-sm font-medium text-phantom-muted hover:text-phantom-text"
                >
                  {showPassword ? 'Hide' : 'Show'}
                </button>
              </div>
            </div>

            {totpEnabled && (
              <div>
                <label
                  htmlFor="login-totp"
                  className="mb-1.5 block text-sm font-medium text-phantom-text"
                >
                  Authenticator code
                </label>
                <input
                  id="login-totp"
                  type="text"
                  inputMode="text"
                  autoComplete="one-time-code"
                  maxLength={11}
                  value={totp}
                  onChange={(event) =>
                    setTotp(
                      event.target.value
                        .replace(/[^0-9a-zA-Z-]/g, '')
                        .slice(0, 11),
                    )
                  }
                  placeholder="123456"
                  className="w-full rounded-lg border border-phantom-border bg-phantom-bg px-4 py-3 text-center text-xl font-bold tracking-[0.3em] text-phantom-text outline-none placeholder:text-phantom-muted/40 focus:border-phantom-accent"
                />
                <p className="mt-1.5 text-xs text-phantom-muted">
                  6-digit code from your authenticator app — or one of your
                  backup codes, if you don’t have it handy.
                </p>
              </div>
            )}

            {loginError && (
              <p className="rounded-lg border border-phantom-danger/40 bg-phantom-danger/10 px-4 py-2.5 text-sm text-phantom-danger">
                {loginError}
              </p>
            )}
            <button
              type="submit"
              disabled={!password || (totpEnabled && !totp.trim()) || loginBusy}
              className="w-full rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110 disabled:cursor-not-allowed disabled:opacity-40"
            >
              {loginBusy ? 'Signing in…' : 'Log in'}
            </button>
          </form>

          <button
            type="button"
            onClick={() => setMode('pair')}
            className="mt-4 w-full text-center text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
          >
            Pair this browser instead
          </button>
        </>
      )}

      {status.kind === 'ready' && mode === 'pair' && (
        <>
          <p className="text-lg font-semibold text-phantom-text">Pair this browser</p>
          <p className="mt-2 text-sm text-phantom-muted">
            Pairing needs an approval tap on your phone, and the session
            lasts 30 days.
          </p>

          {phase === 'entry' ? (
            <>
              <ol className="mt-4 list-decimal space-y-1.5 pl-5 text-sm text-phantom-muted">
                <li>Open the PHANTOM app on your phone.</li>
                <li>Tap <strong className="text-phantom-text">Pair new device</strong>.</li>
                <li>
                  Scan the QR code with another device’s camera, or type the
                  6-digit code shown on your phone here.
                </li>
                <li>Approve the pairing on your phone when it asks.</li>
              </ol>

              <form
                className="mt-6"
                onSubmit={(event) => {
                  event.preventDefault();
                  if (codeValid && !pairBusy) void submitPairing(code);
                }}
              >
                <label
                  htmlFor="pairing-code"
                  className="mb-1.5 block text-sm font-medium text-phantom-text"
                >
                  6-digit pairing code
                </label>
                <input
                  id="pairing-code"
                  type="text"
                  inputMode="numeric"
                  autoComplete="one-time-code"
                  maxLength={6}
                  value={code}
                  onChange={(event) =>
                    setCode(event.target.value.replace(/[^0-9]/g, '').slice(0, 6))
                  }
                  placeholder="123456"
                  className="w-full rounded-lg border border-phantom-border bg-phantom-bg px-4 py-3 text-center text-2xl font-bold tracking-[0.5em] text-phantom-text outline-none placeholder:text-phantom-muted/40 focus:border-phantom-accent"
                />
                {pairError && (
                  <p className="mt-3 rounded-lg border border-phantom-danger/40 bg-phantom-danger/10 px-4 py-2.5 text-sm text-phantom-danger">
                    {pairError}
                  </p>
                )}
                <button
                  type="submit"
                  disabled={!codeValid || pairBusy}
                  className="mt-4 w-full rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110 disabled:cursor-not-allowed disabled:opacity-40"
                >
                  {pairBusy ? 'Sending…' : 'Pair this browser'}
                </button>
              </form>
            </>
          ) : (
            <div className="mt-6 text-center">
              <div className="mx-auto h-10 w-10 animate-spin rounded-full border-2 border-phantom-border border-t-phantom-accent" />
              <p className="mt-4 text-sm font-medium text-phantom-text">
                Waiting for approval on your phone…
              </p>
              <p className="mt-1 text-sm text-phantom-muted">
                Open the PHANTOM app and tap Approve. The code expires in a few
                minutes.
              </p>
              <button
                type="button"
                onClick={() => {
                  cancelled.current = true;
                  setPhase('entry');
                  setPairError(null);
                }}
                className="mt-5 rounded-lg border border-phantom-border px-5 py-2 text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
              >
                Cancel
              </button>
            </div>
          )}

          {passwordSet && (
            <button
              type="button"
              onClick={() => setMode('login')}
              className="mt-4 w-full text-center text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
            >
              Back to password login
            </button>
          )}
        </>
      )}
    </div>
  );
}
