import type { ReactNode } from "react";

/**
 * Scrollable wrapper so wide tables scroll inside their card on
 * narrow screens instead of breaking the page layout. The first
 * column stays visible while scrolling (see globals.css).
 */
export function ResponsiveTable({
  label,
  compact = false,
  children,
}: {
  label: string;
  /** Narrow tables (e.g. two-column summaries) need no scroll width. */
  compact?: boolean;
  children: ReactNode;
}) {
  return (
    <div
      aria-label={label}
      className={compact ? "table-wrap compact" : "table-wrap"}
      role="region"
    >
      {children}
    </div>
  );
}
