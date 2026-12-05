import Link from "next/link";
import { notFound } from "next/navigation";

import { HelpTip } from "@/components/HelpTip";
import {
  ApiError,
  getPublicLadderRobotDetails,
} from "@/lib/api";

function percent(value: number | null) {
  return value === null ? "—" : value.toFixed(2);
}

function dateTime(value: string | null) {
  return value ? value.slice(0, 16).replace("T", " ") : "—";
}

export default async function PublicLadderRobotPage({
  params,
}: {
  params: Promise<{ ladder: string; id: string }>;
}) {
  const { ladder, id } = await params;
  let details;
  try {
    details = await getPublicLadderRobotDetails(ladder, id);
  } catch (caught) {
    if (caught instanceof ApiError && caught.status === 404) {
      notFound();
    }
    throw caught;
  }
  const { robot, summary, opponents } = details;
  const name = `${robot.robot_name ?? robot.robot_id.slice(0, 8)}${
    robot.version_label ? ` ${robot.version_label}` : ""
  }`;

  return (
    <div className="stack">
      <p>
        <Link href="/">← Public ladders</Link>
      </p>
      <section className="card">
        <h1>{name}</h1>
        <p className="muted">
          {details.ladder_name} · {robot.division} division · rank #
          {robot.rank} · owner {robot.owner_username ?? "—"}
          {robot.provisional ? ` · provisional (faced ${robot.pairings} of ${robot.pairings_possible} opponents; rank uses coverage-adjusted APS)` : ""}
        </p>
        <table>
          <tbody>
            <tr>
              <th>
                APS
                <HelpTip
                  label="APS"
                  text="Average percentage score across opponents. Rank uses coverage-adjusted APS, shrunk toward 50 at low pairing coverage."
                />
              </th>
              <td>
                {percent(robot.aps)}
                {summary.aps_ci !== null
                  ? ` ±${summary.aps_ci.toFixed(2)}`
                  : ""}
              </td>
            </tr>
            <tr>
              <th>
                PWIN
                <HelpTip
                  label="PWIN"
                  text="Percentage of opponents this robot outscores on APS."
                />
              </th>
              <td>{percent(summary.pwin)}</td>
            </tr>
            <tr>
              <th>Survival</th>
              <td>{percent(summary.survival)}</td>
            </tr>
            <tr>
              <th>Bullet damage share</th>
              <td>{percent(summary.bullet_damage)}</td>
            </tr>
            <tr>
              <th>Pairings</th>
              <td>{robot.pairings}/{robot.pairings_possible}</td>
            </tr>
            <tr>
              <th>Battles</th>
              <td>{robot.battles}</td>
            </tr>
            <tr>
              <th>Total score</th>
              <td>{robot.total_score}</td>
            </tr>
            <tr>
              <th>Latest battle</th>
              <td>
                {dateTime(summary.latest_battle_at)}
                {summary.latest_battle_id ? (
                  <>
                    {" "}
                    <Link href={`/battles/${summary.latest_battle_id}`}>
                      Watch
                    </Link>
                  </>
                ) : null}
              </td>
            </tr>
          </tbody>
        </table>
        <p>
          <Link href={`/robots/${robot.robot_id}`}>Robot profile</Link>
        </p>
      </section>

      <section className="card" aria-labelledby="opponents-heading">
        <h2 id="opponents-heading">Opponents</h2>
        {opponents.length === 0 ? (
          <p className="muted">No counted battles yet.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Opponent</th>
                <th>APS</th>
                <th>Survival</th>
                <th>Bullet dmg</th>
                <th>Battles</th>
                <th>Latest battle</th>
                <th>Opponent APS</th>
                <th>Opponent rank</th>
              </tr>
            </thead>
            <tbody>
              {opponents.map((opponent) => (
                <tr key={opponent.robot_id}>
                  <td>
                    <Link
                      href={`/public-ladders/${ladder}/robots/${opponent.robot_id}`}
                    >
                      {opponent.robot_name ??
                        opponent.robot_id.slice(0, 8)}
                      {opponent.version_label
                        ? ` ${opponent.version_label}`
                        : ""}
                    </Link>
                  </td>
                  <td>{percent(opponent.aps)}</td>
                  <td>{percent(opponent.survival)}</td>
                  <td>{percent(opponent.bullet_damage)}</td>
                  <td>{opponent.battles}</td>
                  <td>
                    {dateTime(opponent.latest_battle_at)}
                    {opponent.latest_battle_id ? (
                      <>
                        {" "}
                        <Link href={`/battles/${opponent.latest_battle_id}`}>
                          Watch
                        </Link>
                      </>
                    ) : null}
                  </td>
                  <td>{percent(opponent.opponent_aps)}</td>
                  <td>
                    {opponent.opponent_rank
                      ? `#${opponent.opponent_rank}`
                      : "—"}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}
