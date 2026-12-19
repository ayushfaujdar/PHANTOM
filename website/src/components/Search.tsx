import { useCallback, useEffect, useState } from 'react';
import type { MediaItem, SearchResultItem } from '@shared/api-contracts/api-v1';
import {
  ApiError,
  deleteMedia,
  searchMedia,
  useSearchStatus,
} from '../api';
import { formatDateTime } from '../format';
import { ErrorState } from './ErrorState';
import { MediaViewer, ThumbCard } from './Gallery';
import { LoadingState } from './LoadingState';

type TypeFilter = 'all' | 'image' | 'video';

/**
 * Smart Search page (Phase 4): describe a photo in words and the phone
 * finds it. The query is embedded on the phone itself — nothing is sent
 * to any cloud service.
 *
 * The model download and the index build are phone-side actions (the
 * app's Smart Search card); this page shows their status and directs
 * the user there when something is missing. Search only runs against
 * the indexed photos, and the status bar says how many that is.
 */
export function Search({ onUnauthorized }: { onUnauthorized: () => void }) {
  const status = useSearchStatus();
  const [query, setQuery] = useState('');
  const [from, setFrom] = useState('');
  const [to, setTo] = useState('');
  const [type, setType] = useState<TypeFilter>('all');
  const [results, setResults] = useState<SearchResultItem[] | null>(null);
  const [searchedQuery, setSearchedQuery] = useState('');
  const [searching, setSearching] = useState(false);
  const [searchError, setSearchError] = useState<string | null>(null);
  const [searchErrorStatus, setSearchErrorStatus] = useState<number | null>(null);
  const [viewer, setViewer] = useState<MediaItem | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  useEffect(() => {
    if (status.errorStatus === 401 || searchErrorStatus === 401) {
      onUnauthorized();
    }
  }, [status.errorStatus, searchErrorStatus, onUnauthorized]);

  const runSearch = useCallback(
    async (text: string) => {
      const trimmed = text.trim();
      if (!trimmed) return;
      setSearching(true);
      setSearchError(null);
      setSearchErrorStatus(null);
      setNotice(null);
      try {
        const response = await searchMedia({
          q: trimmed,
          from: from ? new Date(`${from}T00:00:00`).getTime() : undefined,
          to: to ? new Date(`${to}T23:59:59.999`).getTime() : undefined,
          type,
          limit: 20,
        });
        setResults(response.results);
        setSearchedQuery(trimmed);
        if (response.indexEmpty) {
          setSearchError(
            'No photos are indexed yet. Build the search index from the ' +
              'PHANTOM app on your phone, then search again.',
          );
        }
      } catch (err) {
        if (err instanceof ApiError && err.status === 409) {
          // model_not_ready: the model is not downloaded yet.
          setSearchError(
            'The search model is not downloaded yet. Download it from ' +
              'the Smart Search card in the PHANTOM app on your phone, ' +
              'then build the search index.',
          );
        } else if (err instanceof ApiError && err.status === 403) {
          setSearchError(
            'Photo access is not granted. Grant it in the PHANTOM app ' +
              'on your phone.',
          );
        } else {
          setSearchError(err instanceof Error ? err.message : 'Search failed.');
        }
        setSearchErrorStatus(err instanceof ApiError ? err.status : null);
        setResults(null);
      } finally {
        setSearching(false);
      }
    },
    [from, to, type],
  );

  const handleDelete = useCallback(
    async (item: MediaItem) => {
      try {
        const result = await deleteMedia(item.id);
        if (result.deleted) {
          setResults((prev) =>
            prev ? prev.filter((r) => r.item.id !== item.id) : prev,
          );
          setViewer(null);
          setNotice(`Deleted ${item.name}.`);
        } else {
          setNotice(result.message ?? `Could not delete ${item.name}.`);
        }
      } catch (err) {
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setNotice(err instanceof Error ? err.message : 'Delete failed.');
      }
    },
    [onUnauthorized],
  );

  if (status.loading && !status.data) {
    return <LoadingState />;
  }
  if (status.error && !status.data) {
    return <ErrorState message={status.error} onRetry={status.refresh} />;
  }

  const data = status.data;
  const modelReady = data?.modelState === 'ready';
  const modelDownloading = data?.modelState === 'downloading';
  const indexed = data?.indexedCount ?? 0;
  const total = data?.totalCount ?? 0;
  const indexing = data?.indexingState === 'indexing';

  return (
    <div>
      <h2 className="text-xl font-semibold">Smart Search</h2>
      <p className="mt-1 text-sm text-phantom-muted">
        Describe a photo — what&apos;s in it, and optionally when — and your
        phone finds it. The search runs entirely on-device.
      </p>

      {/* Index status bar */}
      <div className="mt-5 rounded-xl border border-phantom-border bg-white/[0.03] p-4 text-sm">
        {data == null ? (
          <p className="text-phantom-muted">Loading search status…</p>
        ) : data.modelState === 'not_downloaded' ? (
          <p>
            <span className="font-medium text-phantom-text">Model not downloaded.</span>{' '}
            <span className="text-phantom-muted">
              Download the search model (about 65 MB, one time) from the Smart
              Search card in the PHANTOM app on your phone, then build the
              index.
            </span>
          </p>
        ) : modelDownloading ? (
          <p>
            <span className="font-medium text-phantom-text">Downloading the model…</span>{' '}
            <span className="text-phantom-muted">
              {data.modelDownloadProgress != null
                ? `${Math.round(data.modelDownloadProgress * 100)}% — keep the app open until it finishes.`
                : 'Starting…'}
            </span>
          </p>
        ) : data.modelState === 'error' ? (
          <p>
            <span className="font-medium text-phantom-danger">Model error.</span>{' '}
            <span className="text-phantom-muted">
              {data.error ?? 'The search model could not be loaded.'} Retry the
              download from the PHANTOM app on your phone.
            </span>
          </p>
        ) : indexing ? (
          <p>
            <span className="font-medium text-phantom-text">
              Indexing photos… {indexed} of {total}.
            </span>{' '}
            <span className="text-phantom-muted">
              Search works on the photos indexed so far; the rest appear as
              indexing finishes.
            </span>
          </p>
        ) : indexed === 0 ? (
          <p>
            <span className="font-medium text-phantom-text">Index empty.</span>{' '}
            <span className="text-phantom-muted">
              Build the search index from the Smart Search card in the PHANTOM
              app on your phone ({total} photos to index).
            </span>
          </p>
        ) : indexed < total ? (
          <p>
            <span className="font-medium text-phantom-text">
              {indexed} of {total} photos indexed.
            </span>{' '}
            <span className="text-phantom-muted">
              Search covers the indexed photos only — finish the index from
              the phone app to cover the rest.
            </span>
          </p>
        ) : (
          <p>
            <span className="font-medium text-phantom-text">
              All {total} photos indexed.
            </span>{' '}
            <span className="text-phantom-muted">
              Search is ready
              {data.indexingSkipped > 0
                ? ` (${data.indexingSkipped} photos could not be read and were skipped).`
                : '.'}
            </span>
          </p>
        )}
      </div>

      {/* Search form */}
      <form
        className="mt-5 rounded-xl border border-phantom-border bg-white/[0.03] p-4"
        onSubmit={(event) => {
          event.preventDefault();
          void runSearch(query);
        }}
      >
        <div className="flex flex-wrap gap-3">
          <input
            type="text"
            value={query}
            onChange={(event) => setQuery(event.target.value)}
            placeholder="Describe the photo… e.g. birthday cake with candles"
            aria-label="Describe the photo"
            className="min-w-0 flex-1 rounded-lg border border-phantom-border bg-phantom-bg px-3 py-2 text-sm text-phantom-text placeholder:text-phantom-muted"
          />
          <button
            type="submit"
            disabled={searching || !query.trim() || !modelReady || indexed === 0}
            className="rounded-lg bg-phantom-accent px-5 py-2 text-sm font-semibold text-phantom-bg transition hover:brightness-110 disabled:cursor-not-allowed disabled:opacity-50"
          >
            {searching ? 'Searching…' : 'Search'}
          </button>
        </div>
        <div className="mt-3 flex flex-wrap items-center gap-3 text-sm">
          <label className="flex items-center gap-2 text-phantom-muted">
            From
            <input
              type="date"
              value={from}
              onChange={(event) => setFrom(event.target.value)}
              className="rounded-lg border border-phantom-border bg-phantom-bg px-2 py-1.5 text-phantom-text"
            />
          </label>
          <label className="flex items-center gap-2 text-phantom-muted">
            To
            <input
              type="date"
              value={to}
              onChange={(event) => setTo(event.target.value)}
              className="rounded-lg border border-phantom-border bg-phantom-bg px-2 py-1.5 text-phantom-text"
            />
          </label>
          <label className="flex items-center gap-2 text-phantom-muted">
            Type
            <select
              value={type}
              onChange={(event) => setType(event.target.value as TypeFilter)}
              className="rounded-lg border border-phantom-border bg-phantom-bg px-2 py-1.5 text-phantom-text"
            >
              <option value="all">Photos &amp; videos</option>
              <option value="image">Photos only</option>
              <option value="video">Videos only</option>
            </select>
          </label>
        </div>
        {!modelReady && (
          <p className="mt-3 text-sm text-phantom-muted">
            Search is unavailable until the model is downloaded and the index
            is built — both from the phone app.
          </p>
        )}
      </form>

      {notice && (
        <p className="mt-4 rounded-xl border border-phantom-border bg-white/[0.03] px-4 py-3 text-sm text-phantom-muted">
          {notice}
        </p>
      )}

      {searchError && (
        <div className="mt-4 rounded-xl border border-phantom-border bg-white/[0.03] p-4">
          <p className="text-sm text-phantom-muted">{searchError}</p>
          <button
            type="button"
            onClick={() => void runSearch(query || searchedQuery)}
            disabled={!query.trim() && !searchedQuery}
            className="mt-3 rounded-lg border border-phantom-border px-3 py-1.5 text-sm font-medium text-phantom-text transition hover:bg-white/5 disabled:opacity-50"
          >
            Retry
          </button>
        </div>
      )}

      {searching && (
        <p className="mt-6 text-center text-sm text-phantom-muted">
          Searching your photos…
        </p>
      )}

      {!searching && results !== null && !searchError && (
        <div className="mt-6">
          <p className="text-sm text-phantom-muted">
            {results.length === 0
              ? `No photos matched “${searchedQuery}”. Try different words — the search understands descriptions, not file names.`
              : `${results.length} match${results.length === 1 ? '' : 'es'} for “${searchedQuery}” — best first.`}
          </p>
          {results.length > 0 && (
            <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4">
              {results.map((result) => (
                <div key={result.item.id}>
                  <ThumbCard
                    item={result.item}
                    onOpen={() => setViewer(result.item)}
                    badge={`${Math.round(result.score * 100)}%`}
                  />
                  <p className="mt-1 truncate text-xs text-phantom-muted">
                    {formatDateTime(result.item.dateTaken ?? result.item.dateAdded)}
                  </p>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {viewer && (
        <MediaViewer
          item={viewer}
          onClose={() => setViewer(null)}
          onDelete={() => void handleDelete(viewer)}
          onUnauthorized={onUnauthorized}
        />
      )}
    </div>
  );
}
