import type { PublicLadder, PublicLadderStanding } from "@/lib/api";

import { HelpTip } from "./HelpTip";

function DivisionTable({
  title,
  rows,
}: {
  title: string;
  rows: PublicLadderStanding[];
}) {
  return (
    <>
      <h3>{title}</h3>
      {rows.length === 0 ? (
        <p className="muted">No robots in this division yet.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th>Rank</th>
              <th>Robot</th>
              <th>Owner</th>
              <th>APS<HelpTip label="APS" text="Average percentage score across pairings. Higher is better." /></th>
              <th>Pairings<HelpTip label="Pairings" text="Distinct opponents faced." /></th>
              <th>Battles<HelpTip label="Battles" text="Individual battles fought." /></th>
            </tr>
          </thead>
          <tbody>
            {rows.map((row) => (
              <tr key={row.robot_id}>
                <td>{row.rank}</td>
                <td>
                  {row.robot_name ?? row.robot_id.slice(0, 8)}
                  {row.version_label ? ` ${row.version_label}` : ""}
                  {row.provisional ? (
                    <>
                      {" "}
                      <span className="badge" title="Not enough opponents faced yet for a settled ranking">provisional</span>
                    </>
                  ) : null}
                </td>
                <td>{row.owner_username ?? "—"}</td>
                <td>{row.aps === null ? "—" : row.aps.toFixed(2)}</td>
                <td>{row.pairings}</td>
                <td>{row.battles}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

export function PublicLadderView({ ladder }: { ladder: PublicLadder }) {
  return (
    <section className="card" aria-label={`${ladder.name} standings`}>
      <h2>{ladder.name}</h2>
      <DivisionTable title="Main division" rows={ladder.divisions.main} />
      <DivisionTable
        title="Access division"
        rows={ladder.divisions.access}
      />
    </section>
  );
}
