import type { ReactNode } from 'react';

/** Glassmorphism card: translucent surface over the dark background. */
export function Card({
  title,
  children,
}: {
  title: string;
  children: ReactNode;
}) {
  return (
    <section className="rounded-2xl border border-phantom-border bg-white/[0.03] p-5 shadow-[0_8px_30px_rgba(0,0,0,0.35)] backdrop-blur-md">
      <h2 className="mb-4 text-sm font-semibold uppercase tracking-wider text-phantom-muted">
        {title}
      </h2>
      {children}
    </section>
  );
}

/** One label/value row inside a card. */
export function StatRow({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b border-phantom-border/60 py-2 last:border-b-0">
      <span className="text-sm text-phantom-muted">{label}</span>
      <span className="text-right text-sm font-medium text-phantom-text">{value}</span>
    </div>
  );
}

/** Horizontal usage bar (e.g. storage used vs total). */
export function UsageBar({
  usedBytes,
  totalBytes,
  label,
  suffix = 'used',
}: {
  usedBytes: number;
  totalBytes: number;
  label: string;
  /** Word after the percentage — "used" for storage, "charged" for battery. */
  suffix?: string;
}) {
  const pct = totalBytes > 0 ? Math.min(100, Math.max(0, (usedBytes / totalBytes) * 100)) : 0;
  const color =
    pct >= 90 ? 'bg-phantom-danger' : pct >= 75 ? 'bg-phantom-warn' : 'bg-phantom-accent';
  return (
    <div>
      <div className="mb-1.5 flex items-baseline justify-between">
        <span className="text-sm text-phantom-muted">{label}</span>
        <span className="text-sm font-medium text-phantom-text">{pct.toFixed(1)}% {suffix}</span>
      </div>
      <div className="h-2.5 overflow-hidden rounded-full bg-phantom-border">
        <div className={`h-full rounded-full ${color}`} style={{ width: `${pct}%` }} />
      </div>
    </div>
  );
}
