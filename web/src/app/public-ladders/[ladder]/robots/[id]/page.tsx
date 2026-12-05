import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { HelpTip } from "@/components/HelpTip";
import { EmptyState } from "@/components/PageState";
import {
  ApiError,
  getPublicLadderRobotDetails,
} from "@/lib/api";

export const metadata: Metadata = { title: "Robot standings detail" };

function percent(value: number | null) {
  return value === null ? "—" : value.toFixed(1);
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
        <p className="tip">
          APS and PWIN compare this robot with each opponent (50 is even).
          Survival and bullet damage share show where its score comes from.
          Values are rounded to one decimal; small differences are noise
          until pairing coverage is high.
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
                  ? ` ±${summary.aps_ci.toFixed(1)}`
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
              <th>Survival<HelpTip label="Survival" text="Share of survival score earned across counted battles. Higher means the robot stays alive longer." /></th>
              <td>{percent(summary.survival)}</td>
            </tr>
            <tr>
              <th>Bullet damage share<HelpTip label="Bullet damage share" text="Share of bullet-damage score earned across counted battles. Higher means more of its score comes from shooting." /></th>
              <td>{percent(summary.bullet_damage)}</td>
            </tr>
            <tr>
              <th>Pairings<HelpTip label="Pairings" text="Distinct opponents faced out of the division size. Rank is coverage-adjusted until most opponents are faced." /></th>
              <td>{robot.pairings}/{robot.pairings_possible}</td>
            </tr>
            <tr>
              <th>Battles<HelpTip label="Battles" text="Individual counted battles fought in this ladder." /></th>
              <td>{robot.battles}</td>
            </tr>
            <tr>
              <th>Total score<HelpTip label="Total score" text="Raw accumulated battle score. APS, not total score, drives rank because totals grow with battle count." /></th>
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
          <EmptyState
            title="No counted battles yet."
            actionHref="/"
            actionLabel="Back to standings"
          >
            Opponent metrics appear after this robot finishes scheduled
            ladder battles.
          </EmptyState>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Opponent</th>
                <th>APS<HelpTip label="Opponent APS" text="This robot's average percentage score against that opponent; 50 is even." /></th>
                <th>Survival<HelpTip label="Survival" text="Share of survival score earned across counted battles. Higher means the robot stays alive longer." /></th>
                <th>Bullet dmg<HelpTip label="Opponent bullet damage" text="Bullet-damage score share against that opponent." /></th>
                <th>Battles<HelpTip label="Battles" text="Individual counted battles fought in this ladder." /></th>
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
