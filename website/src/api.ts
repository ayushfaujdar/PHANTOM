import { useEffect, useState } from 'react';
import type {
  DeviceInfoResponse,
  FileListResponse,
  FileRootsResponse,
  FileUploadResponse,
  LoginResponse,
  LoginStatusResponse,
  MediaBucketsResponse,
  MediaDeleteResponse,
  MediaItem,
  MediaListResponse,
  MediaSearchResponse,
  PairResponse,
  PairStatusResponse,
  RevokeAllResponse,
  SearchStatusResponse,
  SessionsResponse,
  StatusResponse,
  ViewTokenResponse,
} from '@shared/api-contracts/api-v1';
import { API } from '@shared/api-contracts/api-v1';

/** localStorage key for the session token (30-day browser sessions). */
const TOKEN_KEY = 'phantom.sessionToken';

/** The stored session token, or null when this browser is not paired. */
export function getStoredToken(): string | null {
  try {
    return localStorage.getItem(TOKEN_KEY);
  } catch {
    return null; // Storage unavailable (private mode): treat as unpaired.
  }
}

export function storeToken(token: string): void {
  try {
    localStorage.setItem(TOKEN_KEY, token);
  } catch {
    // Storage unavailable: the session only lasts for this page load.
  }
}

export function clearStoredToken(): void {
  try {
    localStorage.removeItem(TOKEN_KEY);
  } catch {
    // Nothing to clear.
  }
}

/** An HTTP error from the API, carrying its status code (401, 429, ...). */
export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
  ) {
    super(message);
    this.name = 'ApiError';
  }
}

/** One API call's state: loading, loaded, or failed. */
export interface ApiState<T> {
  data: T | null;
  error: string | null;
  /** HTTP status of the last failure, or null (401 = session invalid). */
  errorStatus: number | null;
  loading: boolean;
  /** Re-run the fetch (used by the Retry button). */
  refresh: () => void;
}

async function fetchJson<T>(url: string, init?: RequestInit): Promise<T> {
  const token = getStoredToken();
  const headers: Record<string, string> = {
    Accept: 'application/json',
    ...((init?.headers as Record<string, string> | undefined) ?? {}),
  };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(url, { ...init, headers });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    const message =
      body && typeof body.message === 'string'
        ? body.message
        : `Request failed (${res.status})`;
    throw new ApiError(res.status, message);
  }
  return (await res.json()) as T;
}

async function postJson<T>(url: string, body: unknown): Promise<T> {
  return fetchJson<T>(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
}

function useApi<T>(url: string, pollMs: number): ApiState<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [errorStatus, setErrorStatus] = useState<number | null>(null);
  const [loading, setLoading] = useState(true);
  const [nonce, setNonce] = useState(0);

  useEffect(() => {
    let cancelled = false;
    let first = true;
    async function load() {
      if (first) setLoading(true);
      try {
        const value = await fetchJson<T>(url);
        if (cancelled) return;
        setData(value);
        setError(null);
        setErrorStatus(null);
      } catch (err) {
        if (cancelled) return;
        // Keep the last good data visible on a transient poll failure;
        // only surface the error when there is nothing to show yet.
        setError(err instanceof Error ? err.message : 'Request failed');
        setErrorStatus(err instanceof ApiError ? err.status : null);
      } finally {
        if (!cancelled) {
          first = false;
          setLoading(false);
        }
      }
    }
    load();
    const id = setInterval(load, pollMs);
    return () => {
      cancelled = true;
      clearInterval(id);
    };
  }, [url, pollMs, nonce]);

  return { data, error, errorStatus, loading, refresh: () => setNonce((n) => n + 1) };
}

/** Server status, polled every 10 s. */
export function useStatus(): ApiState<StatusResponse> {
  return useApi<StatusResponse>(API.status, 10_000);
}

/** Live device info, polled every 30 s (battery/storage change slowly). */
export function useDeviceInfo(): ApiState<DeviceInfoResponse> {
  return useApi<DeviceInfoResponse>(API.deviceInfo, 30_000);
}

/** One-off status check (used to validate a stored token on load). */
export async function checkStatus(): Promise<StatusResponse> {
  return fetchJson<StatusResponse>(API.status);
}

/** A short human-readable label for this browser, shown in session lists. */
export function clientLabel(): string {
  const ua = navigator.userAgent;
  const browser = ua.includes('Edg/')
    ? 'Edge'
    : ua.includes('OPR/')
      ? 'Opera'
      : ua.includes('Firefox/')
        ? 'Firefox'
        : ua.includes('Chrome/')
          ? 'Chrome'
          : ua.includes('Safari/')
            ? 'Safari'
            : 'Browser';
  const os = ua.includes('Windows')
    ? 'Windows'
    : ua.includes('Mac OS X')
      ? 'macOS'
      : ua.includes('Android')
        ? 'Android'
        : ua.includes('iPhone') || ua.includes('iPad')
          ? 'iOS'
          : ua.includes('Linux')
            ? 'Linux'
            : 'Unknown OS';
  return `${browser} · ${os}`;
}

/** Submit a pairing code; the phone owner must then approve it. */
export async function requestPairing(code: string): Promise<PairResponse> {
  return postJson<PairResponse>(API.pairRequest, { code, clientLabel: clientLabel() });
}

/** Poll the outcome of a pairing request. */
export async function fetchPairingStatus(pairingId: string): Promise<PairStatusResponse> {
  const url = `${API.pairStatus}?pairingId=${encodeURIComponent(pairingId)}`;
  return fetchJson<PairStatusResponse>(url);
}

/**
 * Whether remote login is set up: the login page shows the password
 * form only when a password exists, and the authenticator field only
 * when 2FA is enabled. Public (no token) — it reveals setup state,
 * not credentials.
 */
export async function fetchLoginStatus(): Promise<LoginStatusResponse> {
  return fetchJson<LoginStatusResponse>(API.loginStatus);
}

/**
 * Log in with the password (and a TOTP or backup code when 2FA is on).
 * No phone approval is needed. Throws ApiError 401 for a wrong
 * password or code (deliberately the same error for both), 403 when
 * no password is set yet, and 429 when too many attempts locked the
 * login out.
 */
export async function login(password: string, totp?: string): Promise<LoginResponse> {
  return postJson<LoginResponse>(API.login, {
    password,
    totp: totp ? totp : undefined,
    clientLabel: clientLabel(),
  });
}

/** Sign this browser out (revokes its session on the phone). */
export async function logout(): Promise<void> {
  await postJson(API.logout, {});
}

/** List the phone's active paired sessions. */
export async function fetchSessions(): Promise<SessionsResponse> {
  return fetchJson<SessionsResponse>(API.sessions);
}

/** Revoke every paired session, including this browser's. */
export async function revokeAllSessions(): Promise<RevokeAllResponse> {
  return postJson<RevokeAllResponse>(API.revokeAll, {});
}

// ------------------------------------------------------------------
// Gallery (Phase 3)
// ------------------------------------------------------------------

export interface MediaListParams {
  type?: 'image' | 'video' | 'all';
  bucket?: string;
  /** Earliest effective date (epoch millis). */
  from?: number;
  /** Latest effective date (epoch millis). */
  to?: number;
  /** Substring match on the file name. */
  q?: string;
  sort?: 'newest' | 'oldest' | 'largest';
  limit?: number;
  offset?: number;
}

/** One page of photos/videos. */
export async function fetchMediaList(params: MediaListParams): Promise<MediaListResponse> {
  const query = new URLSearchParams();
  if (params.type) query.set('type', params.type);
  if (params.bucket) query.set('bucket', params.bucket);
  if (params.from !== undefined) query.set('from', String(params.from));
  if (params.to !== undefined) query.set('to', String(params.to));
  if (params.q) query.set('q', params.q);
  if (params.sort) query.set('sort', params.sort);
  if (params.limit !== undefined) query.set('limit', String(params.limit));
  if (params.offset !== undefined) query.set('offset', String(params.offset));
  const suffix = query.toString();
  return fetchJson<MediaListResponse>(suffix ? `${API.media}?${suffix}` : API.media);
}

/** Album names with item counts, for the Gallery filter. */
export async function fetchMediaBuckets(): Promise<MediaBucketsResponse> {
  return fetchJson<MediaBucketsResponse>(API.mediaBuckets);
}

/** One item's metadata. */
export async function fetchMediaItem(id: number): Promise<MediaItem> {
  return fetchJson<MediaItem>(API.mediaItem(id));
}

/**
 * Fetches a thumbnail with the session token and returns a blob URL.
 * <img> elements cannot send an Authorization header, so thumbnails
 * are fetched this way; the caller must revoke the URL when done.
 */
export async function fetchThumbBlobUrl(id: number): Promise<string> {
  const token = getStoredToken();
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(API.mediaThumb(id), { headers });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    const message =
      body && typeof body.message === 'string'
        ? body.message
        : `Request failed (${res.status})`;
    throw new ApiError(res.status, message);
  }
  return URL.createObjectURL(await res.blob());
}

/** Deletes one photo/video (the server reports honestly if it cannot). */
export async function deleteMedia(id: number): Promise<MediaDeleteResponse> {
  const token = getStoredToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(API.mediaItem(id), { method: 'DELETE', headers });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    const message =
      body && typeof body.message === 'string'
        ? body.message
        : `Request failed (${res.status})`;
    throw new ApiError(res.status, message);
  }
  return (await res.json()) as MediaDeleteResponse;
}

/**
 * A short-lived token for one media item, for <img>/<video> elements
 * and anchor downloads (which cannot send an Authorization header).
 */
export async function createMediaViewToken(id: number): Promise<ViewTokenResponse> {
  return postJson<ViewTokenResponse>(API.mediaViewToken(id), {});
}

/** Stream URL for a media item, authorised with a view token. */
export function mediaStreamUrl(id: number, viewToken: string, download = false): string {
  const query = new URLSearchParams({ t: viewToken });
  if (download) query.set('download', '1');
  return `${API.mediaStream(id)}?${query.toString()}`;
}

// ------------------------------------------------------------------
// Smart Search (Phase 4)
// ------------------------------------------------------------------

export interface MediaSearchParams {
  /** Description of the photo, e.g. "birthday cake with candles". */
  q: string;
  /** Earliest effective date (epoch millis). */
  from?: number;
  /** Latest effective date (epoch millis). */
  to?: number;
  type?: 'image' | 'video' | 'all';
  limit?: number;
}

/**
 * Semantic photo search. The query is embedded on the phone itself;
 * nothing is sent to any cloud service. Throws ApiError with status
 * 409 when the model is not downloaded yet (error "model_not_ready")
 * and 403 when photo access is not granted.
 */
export async function searchMedia(params: MediaSearchParams): Promise<MediaSearchResponse> {
  const query = new URLSearchParams({ q: params.q });
  if (params.from !== undefined) query.set('from', String(params.from));
  if (params.to !== undefined) query.set('to', String(params.to));
  if (params.type) query.set('type', params.type);
  if (params.limit !== undefined) query.set('limit', String(params.limit));
  return fetchJson<MediaSearchResponse>(`${API.mediaSearch}?${query.toString()}`);
}

/** Model + index readiness, polled while the Search page is open. */
export function useSearchStatus(): ApiState<SearchStatusResponse> {
  return useApi<SearchStatusResponse>(API.searchStatus, 5_000);
}

// ------------------------------------------------------------------
// File Manager (Phase 3)
// ------------------------------------------------------------------

/** Folders the user granted on the phone. */
export async function fetchFileRoots(): Promise<FileRootsResponse> {
  return fetchJson<FileRootsResponse>(API.fileRoots);
}

/** Lists one folder ("" lists the root itself). */
export async function fetchFileList(root: number, path: string): Promise<FileListResponse> {
  const query = new URLSearchParams({ root: String(root), path });
  return fetchJson<FileListResponse>(`${API.files}?${query.toString()}`);
}

/**
 * A short-lived token for one file, for <iframe> previews and anchor
 * downloads (which cannot send an Authorization header).
 */
export async function createFileViewToken(root: number, path: string): Promise<ViewTokenResponse> {
  return postJson<ViewTokenResponse>(API.fileViewToken, { root, path });
}

/** Download/preview URL for a file, authorised with a view token. */
export function fileDownloadUrl(
  root: number,
  path: string,
  viewToken: string,
  inline = false,
): string {
  const query = new URLSearchParams({ root: String(root), path, t: viewToken });
  if (inline) query.set('inline', '1');
  return `${API.fileDownload}?${query.toString()}`;
}

/** Uploads files into a folder. Set overwrite to replace same-named files. */
export async function uploadFiles(
  root: number,
  path: string,
  files: FileList | File[],
  overwrite = false,
): Promise<FileUploadResponse> {
  const form = new FormData();
  for (const file of Array.from(files)) {
    form.append('file', file, file.name);
  }
  const query = new URLSearchParams({ root: String(root), path });
  if (overwrite) query.set('overwrite', 'true');
  const token = getStoredToken();
  const headers: Record<string, string> = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${API.fileUpload}?${query.toString()}`, {
    method: 'POST',
    headers,
    body: form,
  });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    const message =
      body && typeof body.message === 'string'
        ? body.message
        : `Request failed (${res.status})`;
    throw new ApiError(res.status, message);
  }
  return (await res.json()) as FileUploadResponse;
}

/** Creates a subfolder. */
export async function createFolder(root: number, path: string, name: string): Promise<void> {
  await postJson(API.fileMkdir, { root, path, name });
}

/** Renames a file or folder (the caller asks the user to confirm first). */
export async function renameFile(
  root: number,
  path: string,
  newName: string,
): Promise<void> {
  await postJson(API.fileRename, { root, path, newName, confirm: true });
}

/** Deletes a file or folder (the caller asks the user to confirm first). */
export async function deleteFile(root: number, path: string): Promise<void> {
  const query = new URLSearchParams({ root: String(root), path, confirm: 'true' });
  const token = getStoredToken();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const res = await fetch(`${API.files}?${query.toString()}`, {
    method: 'DELETE',
    headers,
  });
  if (!res.ok) {
    const body = await res.json().catch(() => null);
    const message =
      body && typeof body.message === 'string'
        ? body.message
        : `Request failed (${res.status})`;
    throw new ApiError(res.status, message);
  }
}
