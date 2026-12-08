/**
 * Battle-count split for standings rows. `battles` covers every
 * counted battle in the ladder (it feeds APS), while pairings
 * count only current-division opponents, so the total alone
 * reads as unexplained next to pairings (e.g. a mega-access /
 * human-main robot whose human battles dual-count into mega).
 * The split lines up with pairings: division battles are vs
 * current-division opponents, cross-division battles are the
 * dual-counted / promotion-history rest. The scheduler caps
 * battles per pairing (10 by default), so 110 division battles
 * across 11 pairings is the cap working, not a rerun loop.
 * Fields are absent on older payloads: fall back to all-division.
 */
export type BattleSplit = {
  battles: number;
  division_battles?: number;
  cross_division_battles?: number;
};

export function battleSplit(row: BattleSplit): {
  division: number;
  crossDivision: number;
} {
  const division = Math.max(
    0,
    Math.min(row.division_battles ?? row.battles, row.battles),
  );
  const crossDivision = Math.max(
    0,
    row.cross_division_battles ?? row.battles - division,
  );
  return { division, crossDivision };
}

/** Compact cell form: "28+147", or just "28" with no cross battles. */
export function formatBattleSplit(row: BattleSplit): string {
  const { division, crossDivision } = battleSplit(row);
  return crossDivision > 0 ? `${division}+${crossDivision}` : `${division}`;
}

/** Sentence form for titles / status lines. */
export function describeBattleSplit(row: BattleSplit): string {
  const { division, crossDivision } = battleSplit(row);
  const base = `${row.battles} battle${row.battles === 1 ? "" : "s"}`;
  if (crossDivision === 0) {
    return base;
  }
  return (
    `${base} (${division} division + ${crossDivision} ` +
    `cross-division)`
  );
}
