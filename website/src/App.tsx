import { useCallback, useEffect, useState } from 'react';
import {
  ApiError,
  checkStatus,
  clearStoredToken,
  getStoredToken,
  logout,
  useDeviceInfo,
  useStatus,
} from './api';
import { ErrorState } from './components/ErrorState';
import { FileManager } from './components/FileManager';
import { Gallery } from './components/Gallery';
import { LoadingState } from './components/LoadingState';
import { LoginScreen } from './components/LoginScreen';
import { Overview } from './components/Overview';
import { Search } from './components/Search';
import { SessionsCard } from './components/SessionsCard';

/**
 * PHANTOM dashboard, Phase 5: auth-gated Overview, Gallery, Search and
 * File Manager pages. Nav entries exist only for built modules —
 * no placeholders for future phases.
 *
 * States:
 * - Checking: validating the stored session token (if any).
 * - Login: no valid session — the login screen (password + authenticator
 *   code, or pairing as an alternate).
 * - Authed: the selected page (Overview / Gallery / Search / Files).
 * - Unreachable: the phone cannot be reached at all (with a Retry).
 *
 * A 401 from any poll (session expired or revoked) drops back to the
 * login screen; a transient poll failure keeps the last good data
 * visible with a warning banner, as in Phase 1.
 */
type Page = 'overview' | 'gallery' | 'search' | 'files';

export default function App() {
  const [authState, setAuthState] = useState<
    'checking' | 'authed' | 'login' | 'unreachable'
  >('checking');
  const [checkError, setCheckError] = useState('Unknown error');
  const [page, setPage] = useState<Page>('overview');

  const validateSession = useCallback(async () => {
    setAuthState('checking');
    if (!getStoredToken()) {
      setAuthState('login');
      return;
    }
    try {
      await checkStatus();
      setAuthState('authed');
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        clearStoredToken();
        setAuthState('login');
      } else {
        setCheckError(err instanceof Error ? err.message : 'Unknown error');
        setAuthState('unreachable');
      }
    }
  }, []);

  useEffect(() => {
    void validateSession();
  }, [validateSession]);

  const handleSignedOut = useCallback(() => {
    clearStoredToken();
    setAuthState('login');
  }, []);

  const handleSignOut = useCallback(async () => {
    try {
      await logout();
    } catch {
      // Even if the call failed, the local token is dropped — the
      // session can be revoked from the phone app if needed.
    }
    handleSignedOut();
  }, [handleSignedOut]);

  const offline = authState === 'unreachable';

  return (
    <div className="min-h-screen bg-phantom-bg text-phantom-text">
      <header className="border-b border-phantom-border">
        <div className="mx-auto flex max-w-5xl flex-wrap items-baseline gap-3 px-5 py-5">
          <h1 className="text-2xl font-bold tracking-tight">PHANTOM</h1>
          {authState === 'authed' && (
            <nav className="flex items-center gap-1" aria-label="Sections">
              <NavButton
                label="Overview"
                active={page === 'overview'}
                onClick={() => setPage('overview')}
              />
              <NavButton
                label="Gallery"
                active={page === 'gallery'}
                onClick={() => setPage('gallery')}
              />
              <NavButton
                label="Search"
                active={page === 'search'}
                onClick={() => setPage('search')}
              />
              <NavButton
                label="Files"
                active={page === 'files'}
                onClick={() => setPage('files')}
              />
            </nav>
          )}
          <span className="ml-auto flex items-center gap-2 text-sm text-phantom-muted">
            <span
              className={`inline-block h-2.5 w-2.5 rounded-full ${
                offline ? 'bg-phantom-danger' : 'bg-phantom-ok'
              }`}
            />
            {offline ? 'Offline' : 'Connected'}
          </span>
          {authState === 'authed' && (
            <button
              type="button"
              onClick={() => void handleSignOut()}
              className="rounded-lg border border-phantom-border px-3 py-1.5 text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
            >
              Sign out
            </button>
          )}
        </div>
      </header>

      <main className="mx-auto max-w-5xl px-5 py-8">
        {authState === 'checking' && <LoadingState />}
        {authState === 'login' && (
          <LoginScreen onPaired={() => setAuthState('authed')} />
        )}
        {authState === 'unreachable' && (
          <ErrorState message={checkError} onRetry={() => void validateSession()} />
        )}
        {authState === 'authed' && page === 'overview' && (
          <OverviewPage onUnauthorized={handleSignedOut} />
        )}
        {authState === 'authed' && page === 'gallery' && (
          <Gallery onUnauthorized={handleSignedOut} />
        )}
        {authState === 'authed' && page === 'search' && (
          <Search onUnauthorized={handleSignedOut} />
        )}
        {authState === 'authed' && page === 'files' && (
          <FileManager onUnauthorized={handleSignedOut} />
        )}
      </main>

      <footer className="mx-auto max-w-5xl px-5 pb-8 text-xs text-phantom-muted">
        PHANTOM · Phase 5 — served from your phone. Password + authenticator
        login; no data leaves your devices.
      </footer>
    </div>
  );
}

/** One top-nav button. */
function NavButton({
  label,
  active,
  onClick,
}: {
  label: string;
  active: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      onClick={onClick}
      aria-current={active ? 'page' : undefined}
      className={`rounded-lg px-3 py-1.5 text-sm font-medium transition ${
        active
          ? 'bg-white/[0.08] text-phantom-text'
          : 'text-phantom-muted hover:text-phantom-text'
      }`}
    >
      {label}
    </button>
  );
}

/**
 * The authenticated Overview page. Mounted only while authed, so its
 * polling hooks never fire without a session. Any 401 surfaces through
 * onUnauthorized, which drops the app back to the pairing screen.
 */
function OverviewPage({ onUnauthorized }: { onUnauthorized: () => void }) {
  const status = useStatus();
  const device = useDeviceInfo();

  useEffect(() => {
    if (status.errorStatus === 401 || device.errorStatus === 401) {
      onUnauthorized();
    }
  }, [status.errorStatus, device.errorStatus, onUnauthorized]);

  const loading = status.loading || device.loading;
  const failed =
    status.error !== null &&
    device.error !== null &&
    !status.data &&
    !device.data &&
    status.errorStatus !== 401 &&
    device.errorStatus !== 401;
  const errorMessage = status.error ?? device.error ?? 'Unknown error';

  if (loading && !status.data && !device.data) {
    return <LoadingState />;
  }
  if (failed) {
    return (
      <ErrorState
        message={errorMessage}
        onRetry={() => {
          status.refresh();
          device.refresh();
        }}
      />
    );
  }
  if (status.data && device.data) {
    return (
      <>
        {(status.error || device.error) && (
          <p className="mb-4 rounded-lg border border-phantom-warn/40 bg-phantom-warn/10 px-4 py-2.5 text-sm text-phantom-warn">
            Live updates paused — showing the last data received. It will
            refresh automatically when the connection recovers.
          </p>
        )}
        <Overview status={status.data} device={device.data} />
        <div className="mt-4">
          <SessionsCard onSignedOut={onUnauthorized} />
        </div>
      </>
    );
  }
  return (
    <p className="py-24 text-center text-sm text-phantom-muted">
      The phone answered, but returned no device info yet. Try reloading the
      page.
    </p>
  );
}
