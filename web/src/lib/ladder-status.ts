import type { PublicLadders } from "./api";
import { battleSplit, describeBattleSplit } from "./battles.ts";

export type RobotLadderStatus = {
  ladder: string;
  ladderName: string;
  division: string;
  rank: number | null;
  divisionSize: number;
  aps: number | null;
  rankScore: number | null;
  battles: number;
  divisionBattles: number;
  crossDivisionBattles: number;
  noScoreBattles: number;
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
          rankScore: row.rank_score,
          battles: row.battles,
          divisionBattles: battleSplit(row).division,
          crossDivisionBattles: battleSplit(row).crossDivision,
          noScoreBattles: row.no_score_battles ?? 0,
          opponentsFaced: row.pairings,
          opponentsTotal: row.pairings_possible,
          provisional: row.provisional,
        });
      }
    }
  }
  return statuses;
}

export function describeStatus(status: RobotLadderStatus): string {
  const aps = status.aps === null ? "APS —" : `APS ${status.aps.toFixed(2)}`;
  const rankScore =
    status.rankScore === null
      ? "rank score —"
      : `rank score ${status.rankScore.toFixed(2)} (coverage-adjusted)`;
  const rank =
    status.rankScore === null || status.rank === null
      ? "unranked"
      : `#${status.rank} of ${status.divisionSize}`;
  const progress =
    status.battles === 0
      ? "no battles yet — battles are scheduled automatically"
      : `${describeBattleSplit({
          battles: status.battles,
          division_battles: status.divisionBattles,
          cross_division_battles: status.crossDivisionBattles,
        })}, ` +
        `faced ${status.opponentsFaced}/${status.opponentsTotal} opponents`;
  const provisional = status.provisional ? " · provisional" : "";
  // Battles fought but none scored (all 0-0, e.g. double
  // forfeits): APS/rank are undefined despite the pairing
  // coverage, which must not read as "no battles yet".
  const noScore =
    status.battles > 0 && status.aps === null
      ? ` · no scored battles yet (${status.noScoreBattles || status.battles} finished 0-0, e.g. double forfeit)`
      : "";
  return (
    `${status.ladderName}: ${status.division} division, ` +
    `${rank} · ${rankScore} · ${aps} · ${progress}${provisional}${noScore}`
  );
}
