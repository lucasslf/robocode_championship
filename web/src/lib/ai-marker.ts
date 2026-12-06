/**
 * AI-built dot markers only help on mixed surfaces. On an
 * AI-only surface every row would carry the same dot (clutter),
 * and on a human-only surface none would; unknown flags
 * (null/undefined, older payloads) count as neither.
 */
export function shouldShowAiMarkers(
  flags: Iterable<boolean | null | undefined>,
): boolean {
  let hasAi = false;
  let hasHuman = false;
  for (const flag of flags) {
    if (flag === true) hasAi = true;
    if (flag === false) hasHuman = true;
    if (hasAi && hasHuman) return true;
  }
  return false;
}
