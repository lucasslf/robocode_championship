import type { PublicLadderStanding } from "./api";

export function matchesStanding(
  row: PublicLadderStanding,
  query: string,
  currentUserId: string | null,
  mineOnly: boolean,
): boolean {
  if (mineOnly && row.owner_id !== currentUserId) {
    return false;
  }
  const needle = query.trim().toLowerCase();
  if (!needle) {
    return true;
  }
  const haystack = [
    row.robot_name,
    row.version_label,
    row.owner_username,
    row.author_name,
    row.division,
  ]
    .filter(Boolean)
    .join(" ")
    .toLowerCase();
  return needle.split(/\s+/).every((term) => haystack.includes(term));
}
