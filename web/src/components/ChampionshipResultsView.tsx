import Link from "next/link";

import type { ChampionshipResults } from "@/lib/api";

/** Standings + battles tables shared by championship and private
 * ladder detail pages. `robotNames` maps robot/entry ids to display
 * names; entry snapshots and battle result names are fallbacks. */
export function ChampionshipResultsView({
  payload,
  robotNames,
}: {
  payload: ChampionshipResults;
  robotNames: Map<string, string>;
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
  const entryCount =
    championship.entries?.length || championship.robots.length;

  return (
    <>
      <section className="card">
        <h1>{championship.name ?? "Unnamed championship"}</h1>
        <p>
          <span className="badge">{championship.status}</span>{" "}
          <span className="badge">{championship.visibility}</span>{" "}
          {championship.kind === "tournament" ? (
            <>
              <span className="badge">tournament</span>{" "}
              <span className="badge">
                {(championship.format ?? "round_robin").replace("_", "-")}
              </span>{" "}
            </>
          ) : null}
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
        </p>
        {championship.winner ? (
          <p className="alert success">
            Winner:{" "}
            {nameFor(
              championship.winner.entry_id,
              championship.winner.robot_name,
            )}
          </p>
        ) : null}
      </section>

      <section className="card" aria-labelledby="standings-heading">
        <h2 id="standings-heading">Standings</h2>
        {standings.length === 0 ? (
          <p className="muted">No robots in this championship yet.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Rank</th>
                <th>Robot</th>
                <th>APS</th>
                <th>Pairings</th>
                <th>Battles</th>
                <th>Total score</th>
              </tr>
            </thead>
            <tbody>
              {standings.map((row) => (
                <tr key={row.robot_id}>
                  <td>{row.rank}</td>
                  <td>{nameFor(row.robot_id, row.robot_name)}</td>
                  <td>{row.aps === null ? "—" : row.aps.toFixed(2)}</td>
                  <td>{row.pairings}</td>
                  <td>{row.battles}</td>
                  <td>{row.total_score}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>

      <section className="card" aria-labelledby="battles-heading">
        <h2 id="battles-heading">Battles</h2>
        {battles.length === 0 ? (
          <p className="muted">No battles yet.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Robot</th>
                <th>Score</th>
                <th>Robot</th>
                <th>Score</th>
                <th>Status</th>
                <th>Replay</th>
              </tr>
            </thead>
            <tbody>
              {battles.map((battle) => (
                <tr key={battle.battle_id}>
                  <td>{nameFor(battle.robot_1, battle.robot_1_name)}</td>
                  <td>{battle.score_1 ?? "—"}</td>
                  <td>{nameFor(battle.robot_2, battle.robot_2_name)}</td>
                  <td>{battle.score_2 ?? "—"}</td>
                  <td>{battle.status}</td>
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
        )}
      </section>
    </>
  );
}
