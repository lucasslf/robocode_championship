import type { PublicLadders } from "./api";

export type RobotLadderStatus = {
  ladder: string;
  ladderName: string;
  division: string;
  rank: number;
  divisionSize: number;
  aps: number | null;
  battles: number;
  opponentsFaced: number;
  opponentsTotal: number;
  provisional: boolean;
};

/** Owner-facing status of one robot across every public ladder. */
export function robotLadderStatuses(
  data: PublicLadders,
  robotId: string,
): RobotLadderStatus[] {
  const statuses: RobotLadderStatus[] = [];
  for (const ladder of data.ladders) {
    for (const division of ["main", "access"] as const) {
      const rows = ladder.divisions[division];
      const row = rows.find((entry) => entry.robot_id === robotId);
      if (row) {
        statuses.push({
          ladder: ladder.ladder,
          ladderName: ladder.name,
          division,
          rank: row.rank,
          divisionSize: rows.length,
          aps: row.aps,
          battles: row.battles,
          opponentsFaced: row.pairings,
          opponentsTotal: Math.max(rows.length - 1, 0),
          provisional: row.provisional,
        });
      }
    }
  }
  return statuses;
}

export function describeStatus(status: RobotLadderStatus): string {
  const aps = status.aps === null ? "APS —" : `APS ${status.aps.toFixed(2)}`;
  const progress =
    status.battles === 0
      ? "no battles yet — battles are scheduled automatically"
      : `${status.battles} battle${status.battles === 1 ? "" : "s"}, ` +
        `faced ${status.opponentsFaced}/${status.opponentsTotal} opponents`;
  const provisional = status.provisional ? " · provisional" : "";
  return (
    `${status.ladderName}: ${status.division} division, ` +
    `#${status.rank} of ${status.divisionSize} · ${aps} · ${progress}${provisional}`
  );
}
