import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { AiBuiltMarker } from "@/components/AiBuiltMarker";
import { EmptyState } from "@/components/PageState";
import { ResponsiveTable } from "@/components/ResponsiveTable";
import { shouldShowAiMarkers } from "@/lib/ai-marker";
import { ApiError, getPublicLadderRobotDetails } from "@/lib/api";
import { attributionLabel } from "@/lib/attribution";
import { describeBattleSplit } from "@/lib/battles";
import { formatUtc } from "@/lib/format-time";

export const metadata: Metadata = { title: "Robot standings detail" };

function percent(value: number | null) {
  return value === null ? "—" : value.toFixed(1);
}

function dateTime(value: string | null) {
  return formatUtc(value) ?? "—";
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
  // Dot only in the mixed mega rumble, and only when this page's
  // field actually mixes declarations; AI-ladder pages would tag
  // every opponent identically.
  const showAiMarkers =
    ladder === "mega" &&
    shouldShowAiMarkers([
      robot.ai_built,
      ...opponents.map((opponent) => opponent.ai_built),
    ]);

  return (
    <div className="stack">
      <p>
        <Link href={`/?ladder=${encodeURIComponent(ladder)}`}>
          ← Public ladders
        </Link>
      </p>
      <section className="card">
        <h1>
          {name}
          <AiBuiltMarker aiBuilt={robot.ai_built} show={showAiMarkers} />
        </h1>
        <p className="muted">
          {details.ladder_name} · {robot.division} division ·{" "}
          {robot.rank_score === null
            ? robot.battles === 0
              ? "unranked (no battles yet)"
              : `unranked (no scored battles yet: ${robot.no_score_battles ?? robot.battles} finished 0-0, e.g. double forfeit)`
            : `rank #${robot.rank} by rank score ${robot.rank_score.toFixed(1)} (coverage-adjusted APS)`}{" "}
          · owner / author {attributionLabel(robot)}
          {robot.provisional && robot.rank_score !== null ? ` · provisional until scored against at least half of eligible division opponents (${robot.scored_pairings ?? robot.pairings}/${robot.pairings_possible} scored)` : ""}
        </p>
        <p className="tip">
          APS and PWIN compare this robot with each opponent (50 is even).
          Survival and bullet damage share show where its score comes from.
          Values are rounded to one decimal; small differences are noise
          until pairing coverage is high.
        </p>
        <ResponsiveTable compact label="Robot summary">
          <table>
          <tbody>
            <tr>
              <th scope="row">
                APS
              </th>
              <td>
                {percent(robot.aps)}
                {summary.aps_ci !== null
                  ? ` ±${summary.aps_ci.toFixed(1)} (95% CI)`
                  : ""}
              </td>
            </tr>
            <tr>
              <th scope="row">Rank score (coverage-adjusted APS)</th>
              <td>{percent(robot.rank_score)}</td>
            </tr>
            <tr>
              <th scope="row">
                PWIN
              </th>
              <td>{percent(summary.pwin)}</td>
            </tr>
            <tr>
              <th scope="row">Survival</th>
              <td>{percent(summary.survival)}</td>
            </tr>
            <tr>
              <th scope="row">Bullet damage share</th>
              <td>{percent(summary.bullet_damage)}</td>
            </tr>
            <tr>
              <th scope="row">Pairings</th>
              <td>{robot.pairings}/{robot.pairings_possible}</td>
            </tr>
            <tr>
              <th scope="row">Battles</th>
              <td>{describeBattleSplit(robot)}</td>
            </tr>
            {(robot.no_score_battles ?? 0) > 0 ? (
              <tr>
                <th scope="row">No-score battles (0-0)</th>
                <td>
                  {robot.no_score_battles} — excluded from APS; see
                  opponent forfeit notes below
                </td>
              </tr>
            ) : null}
            <tr>
              <th scope="row">Total score</th>
              <td>{robot.total_score}</td>
            </tr>
            <tr>
              <th scope="row">Latest battle</th>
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
        </ResponsiveTable>
        <details className="standings-definitions">
          <summary>What these metrics mean</summary>
          <dl>
            <dt>Rank score</dt>
            <dd>
              The score rank is sorted by: APS adjusted for pairing
              coverage, shrunk toward 50 at low coverage, so a provisional
              robot can rank below a proven robot with lower raw APS.
            </dd>
            <dt>APS</dt>
            <dd>
              Average percentage score across opponents faced in this
              ladder. The ± figure is the 95% confidence interval
              across opponents: APS plausibly sits within that range
              of the shown value, and it narrows as more opponents
              are faced.
            </dd>
            <dt>PWIN</dt>
            <dd>Percentage of opponents this robot outscores on APS.</dd>
            <dt>Survival</dt>
            <dd>
              Share of survival score earned across counted battles. Higher
              means the robot stays alive longer.
            </dd>
            <dt>Bullet damage share</dt>
            <dd>
              Share of bullet-damage score earned across counted battles.
              Higher means more of its score comes from shooting.
            </dd>
            <dt>Pairings</dt>
            <dd>
              Distinct eligible division opponents faced, out of the
              division opponents this robot can face: robots owned
              by the same account never fight or count against each
              other, so they are excluded from both numbers.
              Battles against the other division do not count
              toward pairings (they still feed APS, and those
              opponents are listed below). Provisional until scored
              against at least half of eligible division opponents;
              battles finished 0-0 (e.g. double forfeits) give no
              APS.
            </dd>
            <dt>Battles</dt>
            <dd>
              Individual counted battles fought in this ladder,
              split into division battles (against current-division
              opponents, lining up with pairings) plus
              cross-division battles (dual-counted or
              promotion/relegation history, still feeding APS). The
              scheduler caps battles per pairing at 10, so 110
              division battles across 11 pairings is expected.
            </dd>
            <dt>Total score</dt>
            <dd>
              Raw accumulated battle score. APS, not total score, drives
              rank because totals grow with battle count.
            </dd>
          </dl>
        </details>
        <p>
          <Link href={`/robots/${robot.robot_id}`}>Robot profile</Link>
        </p>
      </section>

      <section className="card" aria-labelledby="opponents-heading">
        <h2 id="opponents-heading">Opponents</h2>
        {opponents.length === 0 ? (
          <EmptyState
            title="No counted battles yet."
            actionHref={`/?ladder=${encodeURIComponent(ladder)}`}
            actionLabel="Back to standings"
          >
            Opponent metrics appear after this robot finishes scheduled
            ladder battles.
          </EmptyState>
        ) : (
          <>
          <p className="muted">
            APS here is this robot&apos;s average percentage score against
            that opponent (50 is even); bullet dmg is its bullet-damage
            score share against that opponent.
            {showAiMarkers ? (
              <>
                {" "}
                <span aria-hidden="true" className="ai-built-marker">
                  •
                </span>{" "}
                marks an AI-built opponent.
              </>
            ) : null}
          </p>
          <ResponsiveTable label="Opponents">
            <table>
            <thead>
              <tr>
                <th scope="col">Opponent</th>
                <th scope="col">APS</th>
                <th scope="col">Survival</th>
                <th scope="col">Bullet dmg</th>
                <th scope="col">Battles</th>
                <th scope="col">Latest battle</th>
                <th scope="col">Opponent APS</th>
                <th scope="col">Opponent rank</th>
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
                    <AiBuiltMarker
                      aiBuilt={opponent.ai_built}
                      show={showAiMarkers}
                    />
                    {(opponent.no_score_battles ?? 0) > 0 ||
                    (opponent.forfeits ?? 0) > 0 ||
                    (opponent.opponent_forfeits ?? 0) > 0 ? (
                      <div className="muted">
                        {(opponent.forfeits ?? 0) > 0 &&
                        (opponent.opponent_forfeits ?? 0) > 0
                          ? "double forfeit"
                          : (opponent.forfeits ?? 0) > 0
                            ? "forfeited"
                            : (opponent.opponent_forfeits ?? 0) > 0
                              ? "opponent forfeited"
                              : "no-score battle"}
                        {opponent.forfeit_reasons?.length
                          ? `: ${opponent.forfeit_reasons
                              .map((reason) => reason.replace(/_/g, " "))
                              .join(", ")}`
                          : ""}
                        {(opponent.no_score_battles ?? 0) > 0
                          ? ` (${opponent.no_score_battles} finished 0-0)`
                          : ""}
                      </div>
                    ) : null}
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
          </ResponsiveTable>
          </>
        )}
      </section>
    </div>
  );
}
