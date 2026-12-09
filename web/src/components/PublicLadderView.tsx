import Link from "next/link";

import type { PublicLadder, PublicLadderStanding } from "@/lib/api";
import { shouldShowAiMarkers } from "@/lib/ai-marker";
import { attributionLabel } from "@/lib/attribution";
import { describeBattleSplit, formatBattleSplit } from "@/lib/battles";

import { AiBuiltMarker } from "./AiBuiltMarker";
import { EmptyState } from "./PageState";
import { ResponsiveTable } from "./ResponsiveTable";

function DivisionTable({
  ladder,
  title,
  rows,
  currentUserId,
  showAiMarkers,
}: {
  ladder: string;
  title: string;
  rows: PublicLadderStanding[];
  currentUserId: string | null;
  showAiMarkers: boolean;
}) {
  return (
    <>
      <div className="division-heading">
        <h3>{title}</h3>
        <span className="badge">
          {rows.length} robot{rows.length === 1 ? "" : "s"}
        </span>
      </div>
      {rows.length === 0 ? (
        <EmptyState
          title="No robots in this division yet."
          actionHref={currentUserId ? "/robots/new" : "/register"}
          actionLabel={currentUserId ? "Upload a robot" : "Register to compete"}
        >
          Robots appear here after they join the public ladder and qualify.
        </EmptyState>
      ) : (
        <ResponsiveTable label={`${title} standings`}>
          <table>
            <thead>
              <tr>
                <th className="rank-cell" scope="col">Rank</th>
                <th scope="col">Robot</th>
                <th scope="col">Owner / author</th>
                <th className="num" scope="col">Rank score</th>
                <th className="num" scope="col">APS</th>
                <th className="num" scope="col">Pairings</th>
                <th className="num" scope="col">Battles</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr
                  className={
                    currentUserId && row.owner_id === currentUserId
                      ? "own-robot"
                      : undefined
                  }
                  key={row.robot_id}
                >
                  <td className="rank-cell">
                    {row.rank_score === null ? (
                      <>
                        —
                        <span className="visually-hidden">
                          {row.battles === 0
                            ? " unranked, no battles yet"
                            : " unranked, no scored battles yet"}
                        </span>
                      </>
                    ) : row.rank !== null && row.rank <= 3 ? (
                      <span className={`rank-pill rank-${row.rank}`}>
                        {row.rank}
                      </span>
                    ) : (
                      row.rank
                    )}
                  </td>
                  <td>
                    <Link
                      className="robot-link"
                      href={`/public-ladders/${ladder}/robots/${row.robot_id}`}
                    >
                      {row.robot_name ?? row.robot_id.slice(0, 8)}
                      {row.version_label ? ` ${row.version_label}` : ""}
                    </Link>
                    <AiBuiltMarker
                      aiBuilt={row.ai_built}
                      show={showAiMarkers}
                    />
                    {currentUserId && row.owner_id === currentUserId ? (
                      <>
                        {" "}
                        <span className="badge own-badge">yours</span>
                      </>
                    ) : null}
                    {row.provisional ? (
                      <>
                        {" "}
                        <span
                          className="badge provisional-badge"
                          title={
                            row.aps === null && row.battles > 0
                              ? `Provisional: no scored pairing yet (${row.no_score_battles ?? row.battles} battle(s) finished 0-0, e.g. double forfeit), so APS is undefined despite facing ${row.pairings}/${row.pairings_possible} division opponents`
                              : `Provisional until scored against at least half of eligible division opponents (${row.scored_pairings ?? row.pairings}/${row.pairings_possible} scored)`
                          }
                        >
                          provisional
                          <span className="visually-hidden">
                            {row.aps === null && row.battles > 0
                              ? `: provisional, no scored pairing yet (${row.no_score_battles ?? row.battles} battle(s) finished 0-0, e.g. double forfeit); APS is undefined until a battle scores`
                              : `: provisional until scored against at least half of eligible division opponents (${row.scored_pairings ?? row.pairings}/${row.pairings_possible} scored); rank uses coverage-adjusted APS until coverage grows`}
                          </span>
                        </span>
                      </>
                    ) : null}
                    {row.aps === null && row.battles > 0 ? (
                      <>
                        {" "}
                        <span
                          className="badge"
                          title="Every counted battle finished 0-0 (for example a double forfeit), so there is no score to rank yet. See the robot detail page for forfeit reasons."
                        >
                          no scored battles
                        </span>
                      </>
                    ) : null}
                  </td>
                  <td className="owner-cell">{attributionLabel(row)}</td>
                  <td className="num score-cell">
                    {row.rank_score === null ? "—" : row.rank_score.toFixed(1)}
                  </td>
                  <td className="num">
                    {row.aps === null ? "—" : row.aps.toFixed(1)}
                  </td>
                  <td className="num">
                    {row.pairings}/{row.pairings_possible}
                  </td>
                  <td
                    className="num"
                    title={`${describeBattleSplit(row)}; division battles line up with pairings, cross-division battles are dual-counted/promotion history and still feed APS`}
                  >
                    {formatBattleSplit(row)}
                    <span className="visually-hidden">
                      {` (${describeBattleSplit(row)})`}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </ResponsiveTable>
      )}
    </>
  );
}

export function PublicLadderView({
  ladder,
  currentUserId = null,
  showAiMarkers,
}: {
  ladder: PublicLadder;
  currentUserId?: string | null;
  /** Computed from the unfiltered field by the caller so a
   * search narrowing to AI rows does not hide the markers.
   * Defaults to the rows at hand. Only mega is mixed; the AI
   * ladder needs no per-row tag and human has none to tag. */
  showAiMarkers?: boolean;
}) {
  const markers =
    showAiMarkers ??
    (ladder.ladder === "mega" &&
      shouldShowAiMarkers(
        [...ladder.divisions.main, ...ladder.divisions.access].map(
          (row) => row.ai_built,
        ),
      ));
  return (
    <section className="card" aria-label={`${ladder.name} standings`}>
      <h2>{ladder.name}</h2>
      <p className="muted">
        Ranked by rank score: APS adjusted for pairing coverage (shrunk
        toward 50 until a robot has faced most of its division), so a
        provisional robot can rank below a proven robot with lower raw APS.
        Robots with no battles yet, or no scored battles yet (every
        battle finished 0-0, e.g. double forfeits), are unranked.
      </p>
      <details className="standings-definitions">
        <summary>What APS, pairings, and battles mean</summary>
        <dl>
          <dt>Rank score</dt>
          <dd>
            The score rows are sorted by: APS adjusted for pairing coverage,
            shrunk toward 50 until a robot has faced most of its division,
            so one lucky battle cannot outrank a proven robot.
          </dd>
          <dt>APS</dt>
          <dd>
            Average percentage score across opponents faced in this
            ladder.
          </dd>
          <dt>Pairings</dt>
          <dd>
            Distinct eligible division opponents faced, out of the
            division opponents this robot can face: robots owned by
            the same account never fight or count against each
            other, so they are excluded from both numbers. Battles
            against the other division do not count toward
            pairings (they still feed APS).
          </dd>
          <dt>Provisional</dt>
          <dd>
            Provisional until scored against at least half of
            eligible division opponents; rank uses
            coverage-adjusted APS until coverage grows. A robot whose
            battles all finished 0-0 (e.g. double forfeits) has no
            APS yet, however many opponents it has faced.
          </dd>
          <dt>Battles</dt>
          <dd>
            Individual counted battles fought in this ladder, shown
            as division battles + cross-division battles (for
            example 28+147). Division battles are against
            current-division opponents and line up with pairings;
            cross-division battles are dual-counted or
            promotion/relegation history and still feed APS. The
            scheduler caps battles per pairing at 10, so 110
            division battles across 11 pairings is expected.
          </dd>
          {markers ? (
            <>
              <dt>
                <span aria-hidden="true" className="ai-built-marker">
                  •
                </span>{" "}
                AI-built
              </dt>
              <dd>
                A robot icon after a robot&apos;s name marks it AI-built.
                Only shown here in the mixed mega rumble; the AI
                ladder needs no per-row tag.
              </dd>
            </>
          ) : null}
        </dl>
      </details>
      <DivisionTable
        currentUserId={currentUserId}
        ladder={ladder.ladder}
        showAiMarkers={markers}
        title="Main division"
        rows={ladder.divisions.main}
      />
      <DivisionTable
        currentUserId={currentUserId}
        ladder={ladder.ladder}
        showAiMarkers={markers}
        title="Access division"
        rows={ladder.divisions.access}
      />
    </section>
  );
}
