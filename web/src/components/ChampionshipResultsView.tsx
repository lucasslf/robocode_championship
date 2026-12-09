import Link from "next/link";

import { shouldShowAiMarkers } from "@/lib/ai-marker";
import type { ChampionshipResults } from "@/lib/api";

import { AiBuiltMarker } from "./AiBuiltMarker";
import { EmptyState } from "./PageState";
import { ResponsiveTable } from "./ResponsiveTable";

/** Standings + battles tables shared by championship and private
 * ladder detail pages. `robotNames` maps robot/entry ids to display
 * names; entry snapshots and battle result names are fallbacks. */
export function ChampionshipResultsView({
  payload,
  robotNames,
  robotAiBuilt,
}: {
  payload: ChampionshipResults;
  robotNames: Map<string, string>;
  /** Catalog ai_built by robot id; fills entries created before
   * the declaration was snapshotted onto the entry. */
  robotAiBuilt?: Map<string, boolean>;
}) {
  const { championship, battles, standings } = payload;
  const entryNames = new Map<string, string>();
  for (const entry of championship.entries ?? []) {
    const label = entry.version_label ? ` ${entry.version_label}` : "";
    entryNames.set(
      entry.entry_id,
      `${entry.robot_name ?? entry.robot_id.slice(0, 8)}${label}`,
    );
  }
  const nameFor = (robotId: string, fallback?: string | null) =>
    entryNames.get(robotId) ??
    robotNames.get(robotId) ??
    fallback ??
    robotId.slice(0, 8);
  // AI-built marker only on a mixed field: an all-AI (or all-human)
  // private ladder would just repeat the same tag on every row.
  const entrySource = new Map<string, string>();
  const entryAiBuilt = new Map<string, boolean | null | undefined>();
  for (const entry of championship.entries ?? []) {
    entrySource.set(entry.entry_id, entry.robot_id);
    entryAiBuilt.set(
      entry.entry_id,
      entry.ai_built ?? robotAiBuilt?.get(entry.robot_id),
    );
  }
  const aiBuiltFor = (
    robotId: string,
    flag?: boolean | null,
    sourceRobotId?: string | null,
  ) =>
    flag ??
    entryAiBuilt.get(robotId) ??
    (sourceRobotId ? robotAiBuilt?.get(sourceRobotId) : undefined) ??
    robotAiBuilt?.get(entrySource.get(robotId) ?? robotId);
  const showAiMarkers = shouldShowAiMarkers([
    ...standings.map((row) =>
      aiBuiltFor(row.robot_id, row.ai_built, row.source_robot_id),
    ),
    ...battles.flatMap((battle) => [
      aiBuiltFor(battle.robot_1, battle.robot_1_ai_built),
      aiBuiltFor(battle.robot_2, battle.robot_2_ai_built),
    ]),
  ]);
  const entryCount =
    championship.entries?.length || championship.robots.length;
  const humanize = (value: string) =>
    value.replace(/_/g, " ").replace(/^./, (c) => c.toUpperCase());
  const retryingCount = battles.filter(
    (b) => b.status === "retrying",
  ).length;
  const failedCount = battles.filter((b) => b.status === "failed").length;
  // Visible retry state: which attempt, and why the last one
  // failed before it started (infra only; a started battle always
  // finishes by result or forfeit and is never retried).
  const battleStatus = (battle: (typeof battles)[number]) => {
    const reason = battle.failure_reason
      ? humanize(battle.failure_reason).toLowerCase()
      : null;
    if (battle.status === "retrying") {
      const attempt = battle.attempts ?? 1;
      return battle.next_retry_at
        ? `Retrying (attempt ${attempt} failed${reason ? `: ${reason}` : ""}; retry scheduled)`
        : `Retrying (attempt ${attempt}${reason ? `; last failure: ${reason}` : ""})`;
    }
    if (battle.status === "failed") {
      const attempts = battle.attempts ?? 1;
      return `Failed (${attempts} attempt${attempts === 1 ? "" : "s"}${reason ? `: ${reason}` : ""})`;
    }
    if (battle.status === "finished") {
      const forfeit1 = battle.result_1?.forfeit;
      const forfeit2 = battle.result_2?.forfeit;
      const forfeitReason =
        battle.result_1?.forfeit_reason ??
        battle.result_2?.forfeit_reason;
      const suffix = forfeitReason
        ? `: ${humanize(forfeitReason).toLowerCase()}`
        : "";
      if (forfeit1 && forfeit2) return `Finished (double forfeit${suffix})`;
      if (forfeit1 || forfeit2) {
        const loser = forfeit1
          ? nameFor(battle.robot_1, battle.robot_1_name)
          : nameFor(battle.robot_2, battle.robot_2_name);
        return `Finished (${loser} forfeited${suffix})`;
      }
    }
    return humanize(battle.status);
  };

  return (
    <>
      <section className="card">
        <h1>{championship.name ?? "Unnamed ladder"}</h1>
        <p>
          <span className="badge">{humanize(championship.status)}</span>{" "}
          <span className="badge">{humanize(championship.visibility)}</span>{" "}
          <span className="badge">{entryCount} robots</span>{" "}
          <span className="badge">
            {championship.battles_per_pairing ?? 1} battle
            {(championship.battles_per_pairing ?? 1) === 1 ? "" : "s"} per
            pairing
          </span>{" "}
          <span className="badge">
            {battles.filter((b) => b.status === "finished").length}/
            {battles.length} battles finished
          </span>
          {retryingCount > 0 ? (
            <>
              {" "}
              <span className="badge">{retryingCount} retrying</span>
            </>
          ) : null}
          {failedCount > 0 ? (
            <>
              {" "}
              <span className="badge">{failedCount} failed</span>
            </>
          ) : null}
        </p>
      </section>

      <section className="card" aria-labelledby="standings-heading">
        <h2 id="standings-heading">Standings</h2>
        {showAiMarkers ? (
          <p className="muted">
            <span aria-hidden="true" className="ai-built-marker">
              •
            </span>{" "}
            marks an AI-built robot in standings and battle rows.
          </p>
        ) : null}
        {standings.length === 0 ? (
          <EmptyState title="No robots in this ladder yet.">
            Robots appear here once they are entered in the ladder.
          </EmptyState>
        ) : (
          <ResponsiveTable label="Private ladder standings">
<table>
            <thead>
              <tr>
                <th className="rank-cell" scope="col">Rank</th>
                <th scope="col">Robot</th>
                <th className="num" scope="col">APS</th>
                <th className="num" scope="col">Pairings</th>
                <th className="num" scope="col">Battles</th>
                <th className="num" scope="col">Total score</th>
              </tr>
            </thead>
            <tbody>
              {standings.map((row) => {
                const possible =
                  row.pairings_possible || Math.max(0, entryCount - 1);
                // Backend flag (coverage under half, or no defined
                // APS); the recomputation is only a fallback for
                // older payloads without it.
                const provisional =
                  row.provisional ??
                  (possible > 0 && row.pairings * 2 < possible);
                return (
                <tr key={row.robot_id}>
                  <td className="rank-cell">{row.rank === null ? "—" : row.rank}</td>
                  <td>
                    {nameFor(row.robot_id, row.robot_name)}
                    <AiBuiltMarker
                      aiBuilt={aiBuiltFor(
                        row.robot_id,
                        row.ai_built,
                        row.source_robot_id,
                      )}
                      show={showAiMarkers}
                    />
                    {provisional ? (
                      <>
                        {" "}
                        <span
                          className="badge provisional-badge"
                          title={
                            row.aps === null && row.battles > 0
                              ? `Provisional: no scored pairing yet (${row.no_score_battles ?? row.battles} battle(s) finished 0-0, e.g. double forfeit), so APS is undefined despite facing ${row.pairings}/${possible} opponents`
                              : `Provisional until scored against at least half of opponents (${row.scored_pairings ?? row.pairings}/${possible} scored)`
                          }
                        >
                          provisional
                          <span className="visually-hidden">
                            {row.aps === null && row.battles > 0
                              ? `: provisional, no scored pairing yet (${row.no_score_battles ?? row.battles} battle(s) finished 0-0, e.g. double forfeit); APS is undefined until a battle scores`
                              : `: provisional until scored against at least half of opponents (${row.scored_pairings ?? row.pairings}/${possible} scored)`}
                          </span>
                        </span>
                      </>
                    ) : null}
                    {row.aps === null && row.battles > 0 ? (
                      <>
                        {" "}
                        <span
                          className="badge"
                          title="Every counted battle finished 0-0 (for example a double forfeit), so there is no score to rank yet."
                        >
                          no scored battles
                        </span>
                      </>
                    ) : null}
                  </td>
                  <td className="num">
                    {row.aps === null ? "—" : row.aps.toFixed(1)}
                  </td>
                  <td className="num">
                    {row.pairings}/{possible}
                  </td>
                  <td className="num">{row.battles}</td>
                  <td className="num">{row.total_score}</td>
                </tr>
                );
              })}
            </tbody>
          </table>
</ResponsiveTable>
        )}
      </section>

      <section className="card" aria-labelledby="battles-heading">
        <h2 id="battles-heading">Battles</h2>
        {battles.length === 0 ? (
          <EmptyState title="No battles yet.">
            Battles appear here once the ladder starts fighting.
          </EmptyState>
        ) : (
          <ResponsiveTable label="Private ladder battles">
<table>
            <thead>
              <tr>
                <th scope="col">Robot</th>
                <th className="num" scope="col">Score</th>
                <th scope="col">Robot</th>
                <th className="num" scope="col">Score</th>
                <th scope="col">Status</th>
                <th scope="col">Replay</th>
              </tr>
            </thead>
            <tbody>
              {battles.map((battle) => (
                <tr key={battle.battle_id}>
                  <td>
                    {nameFor(battle.robot_1, battle.robot_1_name)}
                    <AiBuiltMarker
                      aiBuilt={aiBuiltFor(
                        battle.robot_1,
                        battle.robot_1_ai_built,
                      )}
                      show={showAiMarkers}
                    />
                  </td>
                  <td className="num">{battle.score_1 ?? "—"}</td>
                  <td>
                    {nameFor(battle.robot_2, battle.robot_2_name)}
                    <AiBuiltMarker
                      aiBuilt={aiBuiltFor(
                        battle.robot_2,
                        battle.robot_2_ai_built,
                      )}
                      show={showAiMarkers}
                    />
                  </td>
                  <td className="num">{battle.score_2 ?? "—"}</td>
                  <td>{battleStatus(battle)}</td>
                  <td>
                    {battle.status === "finished" ? (
                      <Link href={`/battles/${battle.battle_id}`}>Watch</Link>
                    ) : (
                      "—"
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
</ResponsiveTable>
        )}
      </section>
    </>
  );
}
