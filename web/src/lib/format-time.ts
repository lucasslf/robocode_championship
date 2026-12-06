/**
 * Shared timestamp rendering: "YYYY-MM-DD HH:MM UTC".
 *
 * API timestamps carry an offset; slicing the raw string would show
 * wall-clock time in whatever offset the server used, unlabeled.
 * Converting through Date and labeling UTC keeps every page honest
 * about which clock it is showing. Null or unparseable input stays
 * null so callers can render their own placeholder.
 */
export function formatUtc(
  value: string | null | undefined,
): string | null {
  if (!value) return null;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return null;
  return `${date.toISOString().slice(0, 16).replace("T", " ")} UTC`;
}
