/**
 * Shown when the API cannot be reached at all (server stopped, Tailscale
 * down, wrong address). Explains the likely cause and offers a retry —
 * the only button on the page, and it does something.
 */
export function ErrorState({
  message,
  onRetry,
}: {
  message: string;
  onRetry: () => void;
}) {
  return (
    <div className="mx-auto max-w-lg rounded-2xl border border-phantom-border bg-white/[0.03] p-6 text-center backdrop-blur-md">
      <p className="text-lg font-semibold text-phantom-text">Can&apos;t reach your phone</p>
      <p className="mt-2 text-sm text-phantom-muted">{message}</p>
      <ul className="mx-auto mt-4 max-w-sm list-disc space-y-1 text-left text-sm text-phantom-muted">
        <li>Is the PHANTOM server running on your phone? Open the app and tap Start server.</li>
        <li>Is Tailscale connected on both the phone and this laptop?</li>
        <li>Is this browser tab pointed at the phone&apos;s current Tailscale address?</li>
      </ul>
      <button
        type="button"
        onClick={onRetry}
        className="mt-6 rounded-lg bg-phantom-accent px-5 py-2.5 text-sm font-semibold text-phantom-bg transition hover:brightness-110"
      >
        Retry
      </button>
    </div>
  );
}
