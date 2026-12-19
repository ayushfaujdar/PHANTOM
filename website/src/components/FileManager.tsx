import { useCallback, useEffect, useRef, useState } from 'react';
import type { FileEntry, FileRootInfo } from '@shared/api-contracts/api-v1';
import {
  ApiError,
  createFileViewToken,
  createFolder,
  deleteFile,
  fetchFileList,
  fetchFileRoots,
  fileDownloadUrl,
  renameFile,
  uploadFiles,
} from '../api';
import { formatBytes, formatDateTime } from '../format';
import { ConfirmDialog } from './ConfirmDialog';
import { ErrorState } from './ErrorState';
import { LoadingState } from './LoadingState';

/**
 * File Manager page: browse the folders granted on the phone (SAF),
 * preview images and PDFs, download, upload, create folders, rename,
 * delete.
 *
 * Navigation state is (root, path segments). Previews and downloads use
 * short-lived view tokens, since <iframe> and anchor downloads cannot
 * send an Authorization header.
 */
export function FileManager({ onUnauthorized }: { onUnauthorized: () => void }) {
  const [roots, setRoots] = useState<FileRootInfo[]>([]);
  const [rootId, setRootId] = useState<number | null>(null);
  const [segments, setSegments] = useState<string[]>([]);
  const [items, setItems] = useState<FileEntry[]>([]);
  const [loadingRoots, setLoadingRoots] = useState(true);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [preview, setPreview] = useState<FileEntry | null>(null);
  const [uploading, setUploading] = useState(false);
  const [dragOver, setDragOver] = useState(false);
  const [showMkdir, setShowMkdir] = useState(false);
  const [mkdirName, setMkdirName] = useState('');
  const [renaming, setRenaming] = useState<FileEntry | null>(null);
  const [renameName, setRenameName] = useState('');
  const [deleting, setDeleting] = useState<FileEntry | null>(null);
  const [overwriteCandidate, setOverwriteCandidate] = useState<File[] | null>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const requestRef = useRef(0);

  const path = segments.join('/');

  const loadList = useCallback(
    async (nextRootId: number, nextSegments: string[]) => {
      const requestId = ++requestRef.current;
      setLoading(true);
      setError(null);
      try {
        const result = await fetchFileList(nextRootId, nextSegments.join('/'));
        if (requestRef.current !== requestId) return;
        setItems(result.items);
      } catch (err) {
        if (requestRef.current !== requestId) return;
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setError(err instanceof Error ? err.message : 'Request failed');
      } finally {
        if (requestRef.current === requestId) setLoading(false);
      }
    },
    [onUnauthorized],
  );

  const loadRoots = useCallback(async () => {
    setLoadingRoots(true);
    setError(null);
    try {
      const result = await fetchFileRoots();
      setRoots(result.roots);
      if (result.roots.length > 0) {
        const first = result.roots[0];
        setRootId((current) => {
          const chosen =
            current !== null && result.roots.some((r) => r.id === current)
              ? current
              : first.id;
          void loadList(chosen, []);
          return chosen;
        });
        setSegments([]);
      }
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onUnauthorized();
        return;
      }
      setError(err instanceof Error ? err.message : 'Request failed');
    } finally {
      setLoadingRoots(false);
    }
  }, [loadList, onUnauthorized]);

  useEffect(() => {
    void loadRoots();
  }, [loadRoots]);

  const navigateTo = useCallback(
    (nextSegments: string[]) => {
      if (rootId === null) return;
      setSegments(nextSegments);
      void loadList(rootId, nextSegments);
    },
    [rootId, loadList],
  );

  const switchRoot = useCallback(
    (nextRootId: number) => {
      setRootId(nextRootId);
      setSegments([]);
      void loadList(nextRootId, []);
    },
    [loadList],
  );

  const refresh = useCallback(() => {
    if (rootId !== null) void loadList(rootId, segments);
  }, [rootId, segments, loadList]);

  const doUpload = useCallback(
    async (files: File[], overwrite: boolean) => {
      if (rootId === null || files.length === 0) return;
      setUploading(true);
      setError(null);
      try {
        const result = await uploadFiles(rootId, path, files, overwrite);
        setNotice(
          `Uploaded ${result.uploaded.length} file${result.uploaded.length === 1 ? '' : 's'}.`,
        );
        refresh();
      } catch (err) {
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        if (err instanceof ApiError && err.status === 409 && !overwrite) {
          // A same-named file exists — ask before replacing it.
          setOverwriteCandidate(files);
          return;
        }
        setError(err instanceof Error ? err.message : 'Upload failed.');
      } finally {
        setUploading(false);
      }
    },
    [rootId, path, refresh, onUnauthorized],
  );

  const handleMkdir = useCallback(async () => {
    if (rootId === null || !mkdirName.trim()) return;
    try {
      await createFolder(rootId, path, mkdirName.trim());
      setShowMkdir(false);
      setMkdirName('');
      refresh();
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onUnauthorized();
        return;
      }
      setError(err instanceof Error ? err.message : 'Could not create the folder.');
    }
  }, [rootId, path, mkdirName, refresh, onUnauthorized]);

  const handleRename = useCallback(async () => {
    if (rootId === null || !renaming || !renameName.trim()) return;
    try {
      await renameFile(rootId, [...segments, renaming.name].join('/'), renameName.trim());
      setRenaming(null);
      setRenameName('');
      refresh();
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onUnauthorized();
        return;
      }
      setError(err instanceof Error ? err.message : 'Rename failed.');
    }
  }, [rootId, segments, renaming, renameName, refresh, onUnauthorized]);

  const handleDelete = useCallback(async () => {
    if (rootId === null || !deleting) return;
    try {
      await deleteFile(rootId, [...segments, deleting.name].join('/'));
      setDeleting(null);
      setNotice(`Deleted ${deleting.name}.`);
      refresh();
    } catch (err) {
      if (err instanceof ApiError && err.status === 401) {
        onUnauthorized();
        return;
      }
      setError(err instanceof Error ? err.message : 'Delete failed.');
    }
  }, [rootId, segments, deleting, refresh, onUnauthorized]);

  const handleDownload = useCallback(
    async (entry: FileEntry) => {
      if (rootId === null) return;
      try {
        const result = await createFileViewToken(
          rootId,
          [...segments, entry.name].join('/'),
        );
        const url = fileDownloadUrl(
          rootId,
          [...segments, entry.name].join('/'),
          result.token,
        );
        const anchor = document.createElement('a');
        anchor.href = url;
        anchor.download = entry.name;
        document.body.appendChild(anchor);
        anchor.click();
        anchor.remove();
      } catch (err) {
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setError(err instanceof Error ? err.message : 'Download failed.');
      }
    },
    [rootId, segments, onUnauthorized],
  );

  const currentRoot = roots.find((r) => r.id === rootId) ?? null;

  if (loadingRoots) return <LoadingState />;

  if (error && roots.length === 0) {
    return <ErrorState message={error} onRetry={() => void loadRoots()} />;
  }

  if (roots.length === 0) {
    return (
      <div className="mx-auto max-w-lg rounded-2xl border border-phantom-border bg-white/[0.03] p-6 text-center backdrop-blur-md">
        <p className="text-lg font-semibold text-phantom-text">No folders granted yet</p>
        <p className="mt-2 text-sm text-phantom-muted">
          The File Manager only shows folders you grant on the phone. Open
          the PHANTOM app, tap &ldquo;Add folder&rdquo; in the Folders card,
          pick a folder (for example Downloads or Documents), then come back
          here and retry.
        </p>
        <button
          type="button"
          onClick={() => void loadRoots()}
          className="mt-6 rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110"
        >
          Retry
        </button>
      </div>
    );
  }

  return (
    <div>
      <div className="mb-4 flex flex-wrap items-center gap-3">
        <label className="flex items-center gap-2 text-sm text-phantom-muted">
          Folder
          <select
            value={rootId ?? ''}
            onChange={(e) => switchRoot(Number(e.target.value))}
            className="rounded-lg border border-phantom-border bg-phantom-surface px-3 py-2 text-sm text-phantom-text"
          >
            {roots.map((root) => (
              <option key={root.id} value={root.id}>
                {root.displayName}
              </option>
            ))}
          </select>
        </label>
        <span className="flex gap-2">
          <button
            type="button"
            onClick={() => setShowMkdir(true)}
            className="rounded-lg border border-phantom-border px-3 py-2 text-sm font-medium text-phantom-text transition hover:bg-white/[0.05]"
          >
            New folder
          </button>
          <button
            type="button"
            onClick={() => fileInputRef.current?.click()}
            disabled={uploading}
            className="rounded-lg border border-phantom-border px-3 py-2 text-sm font-medium text-phantom-text transition hover:bg-white/[0.05] disabled:opacity-50"
          >
            {uploading ? 'Uploading…' : 'Upload files'}
          </button>
          <input
            ref={fileInputRef}
            type="file"
            multiple
            className="hidden"
            onChange={(e) => {
              const files = e.target.files ? Array.from(e.target.files) : [];
              e.target.value = '';
              if (files.length > 0) void doUpload(files, false);
            }}
          />
        </span>
      </div>

      {/* Breadcrumbs */}
      <nav className="mb-4 flex flex-wrap items-center gap-1 text-sm" aria-label="Folder path">
        <button
          type="button"
          onClick={() => navigateTo([])}
          className={`rounded px-1.5 py-0.5 ${
            segments.length === 0
              ? 'font-semibold text-phantom-text'
              : 'text-phantom-accent hover:underline'
          }`}
        >
          {currentRoot?.displayName ?? 'Folder'}
        </button>
        {segments.map((segment, index) => (
          <span key={index} className="flex items-center gap-1">
            <span className="text-phantom-muted">/</span>
            <button
              type="button"
              onClick={() => navigateTo(segments.slice(0, index + 1))}
              className={`rounded px-1.5 py-0.5 ${
                index === segments.length - 1
                  ? 'font-semibold text-phantom-text'
                  : 'text-phantom-accent hover:underline'
              }`}
            >
              {segment}
            </button>
          </span>
        ))}
      </nav>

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

      {error && (
        <p className="mb-4 rounded-lg border border-phantom-danger/40 bg-phantom-danger/10 px-4 py-2.5 text-sm text-phantom-danger">
          {error}
          <button
            type="button"
            onClick={() => {
              setError(null);
              refresh();
            }}
            className="ml-3 underline"
          >
            Retry
          </button>
        </p>
      )}

      <div
        className={`rounded-2xl border bg-white/[0.03] ${
          dragOver ? 'border-phantom-accent' : 'border-phantom-border'
        }`}
        onDragOver={(e) => {
          e.preventDefault();
          setDragOver(true);
        }}
        onDragLeave={() => setDragOver(false)}
        onDrop={(e) => {
          e.preventDefault();
          setDragOver(false);
          const files = Array.from(e.dataTransfer.files);
          if (files.length > 0) void doUpload(files, false);
        }}
      >
        {loading && items.length === 0 ? (
          <div className="py-12">
            <LoadingState />
          </div>
        ) : items.length === 0 ? (
          <p className="px-5 py-12 text-center text-sm text-phantom-muted">
            This folder is empty. Drag files here or use Upload files to add
            some.
          </p>
        ) : (
          <ul className="divide-y divide-phantom-border/60">
            {items.map((entry) => (
              <li key={entry.name} className="flex items-center gap-3 px-4 py-3">
                <span className="w-6 shrink-0 text-center text-base" aria-hidden="true">
                  {entry.type === 'dir' ? '▣' : fileIcon(entry.mimeType)}
                </span>
                <button
                  type="button"
                  onClick={() => {
                    if (entry.type === 'dir') {
                      navigateTo([...segments, entry.name]);
                    } else if (isPreviewable(entry.mimeType)) {
                      setPreview(entry);
                    } else {
                      void handleDownload(entry);
                    }
                  }}
                  className="min-w-0 flex-1 truncate text-left text-sm font-medium text-phantom-text hover:text-phantom-accent"
                  title={entry.name}
                >
                  {entry.name}
                </button>
                <span className="hidden shrink-0 text-xs text-phantom-muted sm:inline">
                  {entry.type === 'file' ? formatBytes(entry.size) : 'Folder'}
                </span>
                <span className="hidden shrink-0 text-xs text-phantom-muted md:inline">
                  {entry.modified > 0 ? formatDateTime(entry.modified) : '—'}
                </span>
                {entry.type === 'file' && (
                  <button
                    type="button"
                    onClick={() => void handleDownload(entry)}
                    className="shrink-0 rounded border border-phantom-border px-2 py-1 text-xs text-phantom-muted transition hover:text-phantom-text"
                  >
                    Download
                  </button>
                )}
                <button
                  type="button"
                  onClick={() => {
                    setRenaming(entry);
                    setRenameName(entry.name);
                  }}
                  className="shrink-0 rounded border border-phantom-border px-2 py-1 text-xs text-phantom-muted transition hover:text-phantom-text"
                >
                  Rename
                </button>
                <button
                  type="button"
                  onClick={() => setDeleting(entry)}
                  className="shrink-0 rounded border border-phantom-danger/60 px-2 py-1 text-xs text-phantom-danger transition hover:bg-phantom-danger/10"
                >
                  Delete
                </button>
              </li>
            ))}
          </ul>
        )}
        {dragOver && (
          <p className="border-t border-phantom-accent px-5 py-3 text-center text-sm text-phantom-accent">
            Drop files to upload them into this folder.
          </p>
        )}
      </div>

      {preview && rootId !== null && (
        <FilePreview
          entry={preview}
          rootId={rootId}
          path={[...segments, preview.name].join('/')}
          onClose={() => setPreview(null)}
          onUnauthorized={onUnauthorized}
        />
      )}

      {showMkdir && (
        <PromptDialog
          title="New folder"
          label="Folder name"
          value={mkdirName}
          onChange={setMkdirName}
          confirmLabel="Create"
          onConfirm={() => void handleMkdir()}
          onCancel={() => {
            setShowMkdir(false);
            setMkdirName('');
          }}
        />
      )}

      {renaming && (
        <PromptDialog
          title={`Rename ${renaming.name}`}
          label="New name"
          value={renameName}
          onChange={setRenameName}
          confirmLabel="Rename"
          onConfirm={() => void handleRename()}
          onCancel={() => {
            setRenaming(null);
            setRenameName('');
          }}
        />
      )}

      {deleting && (
        <ConfirmDialog
          title={`Delete ${deleting.name}?`}
          message={
            deleting.type === 'dir'
              ? 'This deletes the folder and everything inside it from your phone. It cannot be undone.'
              : 'This deletes the file from your phone. It cannot be undone.'
          }
          confirmLabel="Delete"
          onConfirm={() => void handleDelete()}
          onCancel={() => setDeleting(null)}
        />
      )}

      {overwriteCandidate && (
        <ConfirmDialog
          title="Replace existing file?"
          message="A file with the same name already exists in this folder. Replace it with the uploaded file?"
          confirmLabel="Replace"
          onConfirm={() => {
            const files = overwriteCandidate;
            setOverwriteCandidate(null);
            void doUpload(files, true);
          }}
          onCancel={() => setOverwriteCandidate(null)}
        />
      )}
    </div>
  );
}

/** Single-character icon by MIME type (no emoji — text glyphs only). */
function fileIcon(mimeType: string | null): string {
  if (!mimeType) return '▭';
  if (mimeType.startsWith('image/')) return '◧';
  if (mimeType.startsWith('video/')) return '▶';
  if (mimeType.startsWith('audio/')) return '♪';
  if (mimeType === 'application/pdf') return '▤';
  if (mimeType.startsWith('text/')) return '▤';
  return '▭';
}

/** Previewable in the browser: images and PDFs (inline). */
function isPreviewable(mimeType: string | null): boolean {
  if (!mimeType) return false;
  return mimeType.startsWith('image/') || mimeType === 'application/pdf';
}

/** Modal preview for an image or PDF (inline, via a view token). */
function FilePreview({
  entry,
  rootId,
  path,
  onClose,
  onUnauthorized,
}: {
  entry: FileEntry;
  rootId: number;
  path: string;
  onClose: () => void;
  onUnauthorized: () => void;
}) {
  const [url, setUrl] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let cancelled = false;
    createFileViewToken(rootId, path)
      .then((result) => {
        if (!cancelled) setUrl(fileDownloadUrl(rootId, path, result.token, true));
      })
      .catch((err: unknown) => {
        if (cancelled) return;
        if (err instanceof ApiError && err.status === 401) {
          onUnauthorized();
          return;
        }
        setError(err instanceof Error ? err.message : 'Could not preview this file.');
      });
    return () => {
      cancelled = true;
    };
  }, [rootId, path, onUnauthorized]);

  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if (event.key === 'Escape') onClose();
    }
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);

  const isImage = entry.mimeType?.startsWith('image/') ?? false;

  return (
    <div
      className="fixed inset-0 z-50 flex flex-col bg-black/90 p-4"
      role="dialog"
      aria-modal="true"
      aria-label={entry.name}
      onClick={onClose}
    >
      <div className="mx-auto flex w-full max-w-5xl items-center justify-between gap-4 py-2">
        <p className="truncate text-sm font-medium text-white">{entry.name}</p>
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
        {error ? (
          <p className="text-sm text-phantom-muted">{error}</p>
        ) : !url ? (
          <p className="text-sm text-phantom-muted">Loading…</p>
        ) : isImage ? (
          <img
            src={url}
            alt={entry.name}
            className="max-h-full max-w-full rounded-lg object-contain"
          />
        ) : (
          <iframe
            src={url}
            title={entry.name}
            className="h-full w-full rounded-lg bg-white"
          />
        )}
      </div>
    </div>
  );
}

/** Small text-input dialog (new folder, rename). */
function PromptDialog({
  title,
  label,
  value,
  onChange,
  confirmLabel,
  onConfirm,
  onCancel,
}: {
  title: string;
  label: string;
  value: string;
  onChange: (value: string) => void;
  confirmLabel: string;
  onConfirm: () => void;
  onCancel: () => void;
}) {
  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if (event.key === 'Escape') onCancel();
      if (event.key === 'Enter' && value.trim()) onConfirm();
    }
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onCancel, onConfirm, value]);

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4"
      role="dialog"
      aria-modal="true"
      aria-label={title}
      onClick={onCancel}
    >
      <div
        className="w-full max-w-md rounded-2xl border border-phantom-border bg-phantom-surface p-6 shadow-2xl"
        onClick={(event) => event.stopPropagation()}
      >
        <h2 className="text-lg font-semibold text-phantom-text">{title}</h2>
        <label className="mt-4 flex flex-col gap-1 text-xs text-phantom-muted">
          {label}
          <input
            type="text"
            value={value}
            onChange={(e) => onChange(e.target.value)}
            autoFocus
            className="rounded-lg border border-phantom-border bg-phantom-bg px-3 py-2 text-sm text-phantom-text"
          />
        </label>
        <div className="mt-6 flex justify-end gap-3">
          <button
            type="button"
            onClick={onCancel}
            className="rounded-lg border border-phantom-border px-4 py-2 text-sm font-medium text-phantom-muted transition hover:text-phantom-text"
          >
            Cancel
          </button>
          <button
            type="button"
            onClick={onConfirm}
            disabled={!value.trim()}
            className="rounded-lg bg-phantom-accent px-4 py-2 text-sm font-semibold text-phantom-bg transition hover:brightness-110 disabled:opacity-50"
          >
            {confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}
