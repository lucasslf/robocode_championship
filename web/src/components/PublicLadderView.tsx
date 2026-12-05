import Link from "next/link";

import type { PublicLadder, PublicLadderStanding } from "@/lib/api";

import { HelpTip } from "./HelpTip";
import { EmptyState } from "./PageState";

function DivisionTable({
  ladder,
  title,
  rows,
  currentUserId,
}: {
  ladder: string;
  title: string;
  rows: PublicLadderStanding[];
  currentUserId: string | null;
}) {
  return (
    <>
      <h3>{title}</h3>
      {rows.length === 0 ? (
        <EmptyState
          title="No robots in this division yet."
          actionHref={currentUserId ? "/robots/new" : "/register"}
          actionLabel={currentUserId ? "Upload a robot" : "Register to compete"}
        >
          Robots appear here after they join the public ladder and qualify.
        </EmptyState>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Rank</th>
              <th>Robot</th>
              <th>Owner</th>
              <th>APS<HelpTip label="APS" text="Average percentage score across opponents. Rank uses coverage-adjusted APS: shrunk toward 50 until a robot has faced most of its division, so one lucky battle cannot outrank a proven robot." /></th>
              <th>Pairings<HelpTip label="Pairings" text="Distinct opponents faced out of the division size." /></th>
              <th>Battles<HelpTip label="Battles" text="Individual battles fought." /></th>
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
                <td>{row.rank}</td>
                <td>
                  <Link
                    href={`/public-ladders/${ladder}/robots/${row.robot_id}`}
                  >
                    {row.robot_name ?? row.robot_id.slice(0, 8)}
                    {row.version_label ? ` ${row.version_label}` : ""}
                  </Link>
                  {currentUserId && row.owner_id === currentUserId ? (
                    <>
                      {" "}
                      <span className="badge own-badge">yours</span>
                    </>
                  ) : null}
                  {row.provisional ? (
                    <>
                      {" "}
                      <span className="badge" title={`Provisional: faced ${row.pairings} of ${row.pairings_possible} opponents. Rank uses coverage-adjusted APS until coverage grows.`}>provisional</span>
                    </>
                  ) : null}
                </td>
                <td>{row.owner_username ?? "—"}</td>
                <td>{row.aps === null ? "—" : row.aps.toFixed(1)}</td>
                <td>{row.pairings}/{row.pairings_possible}</td>
                <td>{row.battles}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

export function PublicLadderView({
  ladder,
  currentUserId = null,
}: {
  ladder: PublicLadder;
  currentUserId?: string | null;
}) {
  return (
    <section className="card" aria-label={`${ladder.name} standings`}>
      <h2>{ladder.name}</h2>
      <DivisionTable currentUserId={currentUserId} ladder={ladder.ladder} title="Main division" rows={ladder.divisions.main} />
      <DivisionTable
        currentUserId={currentUserId}
        ladder={ladder.ladder}
        title="Access division"
        rows={ladder.divisions.access}
      />
    </section>
  );
}
