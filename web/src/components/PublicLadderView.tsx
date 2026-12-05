import Link from "next/link";

import type { PublicLadder, PublicLadderStanding } from "@/lib/api";

import { ResponsiveTable } from "./ResponsiveTable";

function DivisionTable({
  ladder,
  title,
  rows,
}: {
  ladder: string;
  title: string;
  rows: PublicLadderStanding[];
}) {
  return (
    <>
      <h3>{title}</h3>
      {rows.length === 0 ? (
        <p className="muted">No robots in this division yet.</p>
      ) : (
        <ResponsiveTable label={`${title} standings`}>
          <table>
            <thead>
              <tr>
                <th scope="col">Rank</th>
                <th scope="col">Robot</th>
                <th scope="col">Owner</th>
                <th scope="col">APS</th>
                <th scope="col">Pairings</th>
                <th scope="col">Battles</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.robot_id}>
                  <td>{row.rank}</td>
                  <td>
                    <Link
                      href={`/public-ladders/${ladder}/robots/${row.robot_id}`}
                    >
                      {row.robot_name ?? row.robot_id.slice(0, 8)}
                      {row.version_label ? ` ${row.version_label}` : ""}
                    </Link>
                    {row.provisional ? (
                      <>
                        {" "}
                        <span className="badge">
                          provisional
                          <span className="visually-hidden">
                            {`: faced ${row.pairings} of ${row.pairings_possible} opponents; rank uses coverage-adjusted APS until coverage grows`}
                          </span>
                        </span>
                      </>
                    ) : null}
                  </td>
                  <td>{row.owner_username ?? "—"}</td>
                  <td>{row.aps === null ? "—" : row.aps.toFixed(2)}</td>
                  <td>
                    {row.pairings}/{row.pairings_possible}
                  </td>
                  <td>{row.battles}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </ResponsiveTable>
      )}
    </>
  );
}

export function PublicLadderView({ ladder }: { ladder: PublicLadder }) {
  return (
    <section className="card" aria-label={`${ladder.name} standings`}>
      <h2>{ladder.name}</h2>
      <details className="standings-definitions">
        <summary>What APS, pairings, and battles mean</summary>
        <dl>
          <dt>APS</dt>
          <dd>
            Average percentage score across opponents. Rank uses
            coverage-adjusted APS: shrunk toward 50 until a robot has faced
            most of its division, so one lucky battle cannot outrank a proven
            robot.
          </dd>
          <dt>Pairings</dt>
          <dd>Distinct opponents faced out of the division size.</dd>
          <dt>Battles</dt>
          <dd>Individual battles fought.</dd>
        </dl>
      </details>
      <DivisionTable
        ladder={ladder.ladder}
        title="Main division"
        rows={ladder.divisions.main}
      />
      <DivisionTable
        ladder={ladder.ladder}
        title="Access division"
        rows={ladder.divisions.access}
      />
    </section>
  );
}
