/** Animated placeholder shown while the first API call is in flight. */
export function LoadingState() {
  return (
    <div
      className="flex flex-col items-center gap-4 py-24"
      role="status"
      aria-label="Loading device info"
    >
      <div className="h-10 w-10 animate-spin rounded-full border-2 border-phantom-border border-t-phantom-accent" />
      <p className="text-sm text-phantom-muted">Connecting to your phone…</p>
    </div>
  );
}
