import { useCallback, useEffect, useRef, useState } from 'react';
import type { MediaItem } from '@shared/api-contracts/api-v1';
import {
  ApiError,
  createMediaViewToken,
  deleteMedia,
  fetchMediaBuckets,
  fetchMediaList,
  fetchThumbBlobUrl,
  mediaStreamUrl,
} from '../api';
import { formatBytes, formatDateTime, formatVideoDuration } from '../format';
import { ConfirmDialog } from './ConfirmDialog';
import { ErrorState } from './ErrorState';
import { LoadingState } from './LoadingState';

const PAGE_SIZE = 50;

type MediaTypeFilter = 'all' | 'image' | 'video';
type MediaSort = 'newest' | 'oldest' | 'largest';

interface Filters {
  type: MediaTypeFilter;
  bucket: string;
  from: string;
  to: string;
  q: string;
  sort: MediaSort;
}

const DEFAULT_FILTERS: Filters = {
  type: 'all',
  bucket: '',
  from: '',
  to: '',
  q: '',
  sort: 'newest',
};

/**
 * Gallery page: photo/video grid from MediaStore, with filters, a
 * full-screen viewer (image or video playback), download and delete.
 *
 * Thumbnails are fetched with the session token into blob URLs (<img>
 * cannot send an Authorization header); the viewer uses a short-lived
 * view token so <video> can stream with HTTP range support.
 */
export function Gallery({ onUnauthorized }: { onUnauthorized: () => void }) {
  const [items, setItems] = useState<MediaItem[]>([]);
  const [total, setTotal] = useState(0);
  const [hasMore, setHasMore] = useState(false);
  const [limitedAccess, setLimitedAccess] = useState(false);
  const [buckets, setBuckets] = useState<{ name: string; count: number }[]>([]);
  const [filters, setFilters] = useState<Filters>(DEFAULT_FILTERS);
  const [searchInput, setSearchInput] = useState('');
  const [loading, setLoading] = useState(true);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [errorStatus, setErrorStatus] = useState<number | null>(null);
  const [viewer, setViewer] = useState<MediaItem | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const requestRef = useRef(0);

  const load = useCallback(
    async (nextFilters: Filters, offset: number, append: boolean) => {
      const requestId = ++requestRef.current;
      if (append) {
        setLoadingMore(true);
      } else {
        setLoading(true);
      }
      setError(null);
      setErrorStatus(null);
      try {
        const fromMs = nextFilters.from
          ? new Date(`${nextFilters.from}T00:00:00`).getTime()
          : undefined;
        const toMs = nextFilters.to
          ? new Date(`${nextFilters.to}T23:59:59.999`).getTime()
          : undefined;
        const result = await fetchMediaList({
          type: nextFilters.type,
          bucket: nextFilters.bucket || undefined,
          from: fromMs,
          to: toMs,
          q: nextFilters.q || undefined,
          sort: nextFilters.sort,
          limit: PAGE_SIZE,
          offset,
        });
        if (requestRef.current !== requestId) return;
        setItems((prev) => (append ? [...prev, ...result.items] : result.items));
        setTotal(result.total);
        setHasMore(result.hasMore);
        setLimitedAccess(result.limitedAccess);
      } catch (err) {
        if (requestRef.current !== requestId) return;
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setError(err instanceof Error ? err.message : 'Request failed');
        setErrorStatus(err instanceof ApiError ? err.status : null);
      } finally {
        if (requestRef.current === requestId) {
          setLoading(false);
          setLoadingMore(false);
        }
      }
    },
    [onUnauthorized],
  );

  // Initial load + buckets.
  useEffect(() => {
    void load(DEFAULT_FILTERS, 0, false);
    fetchMediaBuckets()
      .then((result) => setBuckets(result.buckets))
      .catch((err: unknown) => {
        if (err instanceof ApiError && err.status === 401) onUnauthorized();
        // Buckets are a convenience filter; a failed load just leaves
        // the dropdown empty instead of breaking the page.
      });
  }, [load, onUnauthorized]);

  // Debounced search: typing waits 500 ms before reloading.
  useEffect(() => {
    const id = window.setTimeout(() => {
      setFilters((prev) => {
        if (prev.q === searchInput) return prev;
        const next = { ...prev, q: searchInput };
        void load(next, 0, false);
        return next;
      });
    }, 500);
    return () => window.clearTimeout(id);
  }, [searchInput, load]);

  const applyFilters = useCallback(
    (patch: Partial<Filters>) => {
      setFilters((prev) => {
        const next = { ...prev, ...patch };
        void load(next, 0, false);
        return next;
      });
    },
    [load],
  );

  const handleDelete = useCallback(
    async (item: MediaItem) => {
      try {
        const result = await deleteMedia(item.id);
        if (result.deleted) {
          setItems((prev) => prev.filter((it) => it.id !== item.id));
          setTotal((prev) => Math.max(0, prev - 1));
          setViewer(null);
          setNotice(`Deleted ${item.name}.`);
        } else {
          // Android refused without an on-phone confirmation, or the
          // delete failed — the message says what to do. The item stays.
          setNotice(
            result.message ?? `Could not delete ${item.name}.`,
          );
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

  const permissionDenied = errorStatus === 403;

  return (
    <div>
      <div className="mb-4 flex flex-wrap items-end gap-3">
        <label className="flex flex-col gap-1 text-xs text-phantom-muted">
          Type
          <select
            value={filters.type}
            onChange={(e) => applyFilters({ type: e.target.value as MediaTypeFilter })}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          >
            <option value="all">All media</option>
            <option value="image">Photos</option>
            <option value="video">Videos</option>
          </select>
        </label>
        <label className="flex flex-col gap-1 text-xs text-phantom-muted">
          Album
          <select
            value={filters.bucket}
            onChange={(e) => applyFilters({ bucket: e.target.value })}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          >
            <option value="">All albums</option>
            {buckets.map((bucket) => (
              <option key={bucket.name} value={bucket.name}>
                {bucket.name} ({bucket.count})
              </option>
            ))}
          </select>
        </label>
        <label className="flex flex-col gap-1 text-xs text-phantom-muted">
          From
          <input
            type="date"
            value={filters.from}
            onChange={(e) => applyFilters({ from: e.target.value })}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          />
        </label>
        <label className="flex flex-col gap-1 text-xs text-phantom-muted">
          To
          <input
            type="date"
            value={filters.to}
            onChange={(e) => applyFilters({ to: e.target.value })}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          />
        </label>
        <label className="flex flex-col gap-1 text-xs text-phantom-muted">
          Sort
          <select
            value={filters.sort}
            onChange={(e) => applyFilters({ sort: e.target.value as MediaSort })}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          >
            <option value="newest">Newest first</option>
            <option value="oldest">Oldest first</option>
            <option value="largest">Largest first</option>
          </select>
        </label>
        <label className="flex min-w-40 flex-1 flex-col gap-1 text-xs text-phantom-muted">
          Search by file name
          <input
            type="search"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            placeholder="e.g. IMG_2026"
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text placeholder:text-phantom-muted/60"
          />
        </label>
      </div>

      {limitedAccess && (
        <p className="mb-4 rounded-lg border border-phantom-warn/40 bg-phantom-warn/10 px-4 py-2.5 text-sm text-phantom-warn">
          Limited photo access — only the photos you selected on the phone
          are visible here. Open the PHANTOM app and choose more photos to
          see the rest.
        </p>
      )}

      {notice && (
        <p className="mb-4 rounded-lg border border-phantom-border bg-white/[0.03] px-4 py-2.5 text-sm text-phantom-text">
          {notice}
          <button
            type="button"
            onClick={() => setNotice(null)}
            className="ml-3 text-phantom-muted underline"
          >
            Dismiss
          </button>
        </p>
      )}

      {loading && items.length === 0 ? (
        <LoadingState />
      ) : error && items.length === 0 ? (
        permissionDenied ? (
          <div className="mx-auto max-w-lg rounded-2xl border border-phantom-border bg-white/[0.03] p-6 text-center backdrop-blur-md">
            <p className="text-lg font-semibold text-phantom-text">
              Photo access is not granted
            </p>
            <p className="mt-2 text-sm text-phantom-muted">
              The Gallery needs photo access on your phone. Open the PHANTOM
              app, tap &ldquo;Grant photo access&rdquo; in the Photos card,
              then come back here and retry.
            </p>
            <button
              type="button"
              onClick={() => void load(filters, 0, false)}
              className="mt-6 rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110"
            >
              Retry
            </button>
          </div>
        ) : (
          <ErrorState message={error} onRetry={() => void load(filters, 0, false)} />
        )
      ) : items.length === 0 ? (
        <p className="py-24 text-center text-sm text-phantom-muted">
          No photos or videos match these filters. Try clearing the search
          or choosing a different album.
        </p>
      ) : (
        <>
          <p className="mb-3 text-sm text-phantom-muted">
            Showing {items.length} of {total} item{total === 1 ? '' : 's'}
          </p>
          <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-5">
            {items.map((item) => (
              <ThumbCard key={item.id} item={item} onOpen={() => setViewer(item)} />
            ))}
          </div>
          {hasMore && (
            <div className="mt-6 text-center">
              <button
                type="button"
                disabled={loadingMore}
                onClick={() => void load(filters, items.length, true)}
                className="rounded-lg border border-phantom-border px-5 py-2.5 text-sm font-medium text-phantom-text transition hover:bg-white/[0.05] disabled:opacity-50"
              >
                {loadingMore ? 'Loading…' : 'Load more'}
              </button>
            </div>
          )}
        </>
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

/**
 * One grid tile: thumbnail (blob URL), video badge, file name.
 * Exported for reuse by the Search page; [badge] shows an optional
 * overlay (the similarity score on search results).
 */
export function ThumbCard({
  item,
  onOpen,
  badge,
}: {
  item: MediaItem;
  onOpen: () => void;
  badge?: string;
}) {
  const [src, setSrc] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let cancelled = false;
    let url: string | null = null;
    fetchThumbBlobUrl(item.id)
      .then((blobUrl) => {
        if (cancelled) {
          URL.revokeObjectURL(blobUrl);
          return;
        }
        url = blobUrl;
        setSrc(blobUrl);
      })
      .catch(() => {
        if (!cancelled) setFailed(true);
      });
    return () => {
      cancelled = true;
      if (url) URL.revokeObjectURL(url);
    };
  }, [item.id]);

  return (
    <button
      type="button"
      onClick={onOpen}
      className="group relative aspect-square overflow-hidden rounded-xl border border-phantom-border bg-phantom-surface text-left transition hover:border-phantom-accent"
      aria-label={`Open ${item.name}`}
    >
      {src ? (
        <img
          src={src}
          alt={item.name}
          loading="lazy"
          className="h-full w-full object-cover"
        />
      ) : (
        <span className="flex h-full w-full items-center justify-center px-2 text-center text-xs text-phantom-muted">
          {failed ? 'No preview' : 'Loading…'}
        </span>
      )}
      {item.type === 'video' && item.durationMs != null && (
        <span className="absolute bottom-2 right-2 rounded bg-black/70 px-1.5 py-0.5 text-xs text-white">
          {formatVideoDuration(item.durationMs)}
        </span>
      )}
      {badge && (
        <span className="absolute left-2 top-2 rounded bg-black/70 px-1.5 py-0.5 text-xs text-white">
          {badge}
        </span>
      )}
      <span className="absolute inset-x-0 bottom-0 truncate bg-gradient-to-t from-black/80 to-transparent px-2 pb-1.5 pt-6 text-xs text-white opacity-0 transition group-hover:opacity-100">
        {item.name}
      </span>
    </button>
  );
}

/** Full-screen viewer: image or video, metadata, download, delete. Exported for reuse by the Search page. */
export function MediaViewer({
  item,
  onClose,
  onDelete,
  onUnauthorized,
}: {
  item: MediaItem;
  onClose: () => void;
  onDelete: () => void;
  onUnauthorized: () => void;
}) {
  const [viewUrl, setViewUrl] = useState<string | null>(null);
  const [viewError, setViewError] = useState<string | null>(null);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [downloading, setDownloading] = useState(false);

  useEffect(() => {
    let cancelled = false;
    createMediaViewToken(item.id)
      .then((result) => {
        if (!cancelled) setViewUrl(mediaStreamUrl(item.id, result.token));
      })
      .catch((err: unknown) => {
        if (cancelled) return;
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setViewError(err instanceof Error ? err.message : 'Could not load this file.');
      });
    return () => {
      cancelled = true;
    };
  }, [item.id, onUnauthorized]);

  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if (event.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const handleDownload = useCallback(async () => {
    setDownloading(true);
    try {
      const result = await createMediaViewToken(item.id);
      const url = mediaStreamUrl(item.id, result.token, true);
      const anchor = document.createElement('a');
      anchor.href = url;
      anchor.download = item.name;
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onUnauthorized();
        return;
      }
      setViewError(err instanceof Error ? err.message : 'Download failed.');
    } finally {
      setDownloading(false);
    }
  }, [item.id, item.name, onUnauthorized]);

  const effectiveDate = item.dateTaken ?? item.dateAdded;

  return (
    <div
      className="fixed inset-0 z-50 flex flex-col bg-black/90 p-4"
      role="dialog"
      aria-modal="true"
      aria-label={item.name}
      onClick={onClose}
    >
      <div className="mx-auto flex w-full max-w-5xl items-center justify-between gap-4 py-2">
        <p className="truncate text-sm font-medium text-white">{item.name}</p>
        <button
          type="button"
          onClick={onClose}
          className="rounded-lg border border-white/20 px-3 py-1.5 text-sm text-white"
        >
          Close
        </button>
      </div>
      <div
        className="mx-auto flex min-h-0 w-full max-w-5xl flex-1 items-center justify-center"
        onClick={(event) => event.stopPropagation()}
      >
        {viewError ? (
          <p className="text-sm text-phantom-muted">{viewError}</p>
        ) : !viewUrl ? (
          <p className="text-sm text-phantom-muted">Loading…</p>
        ) : item.type === 'video' ? (
          <video
            src={viewUrl}
            controls
            autoPlay
            className="max-h-full max-w-full rounded-lg"
          />
        ) : (
          <img
            src={viewUrl}
            alt={item.name}
            className="max-h-full max-w-full rounded-lg object-contain"
          />
        )}
      </div>
      <div
        className="mx-auto flex w-full max-w-5xl flex-wrap items-center gap-x-6 gap-y-2 py-3 text-sm text-phantom-muted"
        onClick={(event) => event.stopPropagation()}
      >
        <span>{formatBytes(item.size)}</span>
        {item.width != null && item.height != null && (
          <span>
            {item.width} × {item.height}
          </span>
        )}
        {item.durationMs != null && <span>{formatVideoDuration(item.durationMs)}</span>}
        <span>{formatDateTime(effectiveDate)}</span>
        {item.bucket && <span>Album: {item.bucket}</span>}
        <span className="ml-auto flex gap-2">
          <button
            type="button"
            onClick={() => void handleDownload()}
            disabled={downloading}
            className="rounded-lg border border-white/20 px-3 py-1.5 text-sm font-medium text-white transition hover:bg-white/10 disabled:opacity-50"
          >
            {downloading ? 'Preparing…' : 'Download'}
          </button>
          <button
            type="button"
            onClick={() => setConfirmDelete(true)}
            className="rounded-lg border border-phantom-danger/60 px-3 py-1.5 text-sm font-medium text-phantom-danger transition hover:bg-phantom-danger/10"
          >
            Delete
          </button>
        </span>
      </div>
      {confirmDelete && (
        <ConfirmDialog
          title={`Delete ${item.name}?`}
          message="This deletes the file from your phone. It cannot be undone. On Android 11+, deleting media another app created may need a confirmation on the phone itself — if so, you will be told here and the file will stay."
          confirmLabel="Delete"
          onConfirm={() => {
            setConfirmDelete(false);
            onDelete();
          }}
          onCancel={() => setConfirmDelete(false)}
        />
      )}
    </div>
  );
}
