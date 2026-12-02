import Link from "next/link";
import { notFound } from "next/navigation";

import {
  ApiError,
  getChampionshipResults,
  listRobots,
  type ChampionshipResults,
} from "@/lib/api";

export default async function ChampionshipPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = await params;
  let payload: ChampionshipResults;
  try {
    payload = await getChampionshipResults(id);
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) {
      notFound();
    }
    throw e;
  }
  const { championship, battles, standings } = payload;

  // Robot display names from robot-service; battle results carry the
  // in-engine name, which is the fallback for robots since deleted.
  const robotNames = new Map<string, string>();
  try {
    for (const robot of await listRobots()) {
      robotNames.set(robot.id, robot.name);
    }
  } catch {
    // Standings still render with result names / ids.
  }
  const nameFor = (robotId: string, fallback?: string | null) =>
    robotNames.get(robotId) ?? fallback ?? robotId.slice(0, 8);

  return (
    <div className="stack">
      <p>
        <Link href="/championships">← All championships</Link>
      </p>
      <section className="card">
        <h1>{championship.name ?? "Unnamed championship"}</h1>
        <p>
          <span className="badge">{championship.status}</span>{" "}
          <span className="badge">{championship.robots.length} robots</span>{" "}
          <span className="badge">
            {battles.filter((b) => b.status === "finished").length}/
            {battles.length} battles finished
          </span>
        </p>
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
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}
