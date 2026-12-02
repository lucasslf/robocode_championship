import Link from "next/link";

import {
  ApiError,
  listChampionships,
  listMyChampionships,
  type Championship,
} from "@/lib/api";
import { getCurrentUser, sessionToken } from "@/lib/session";

export default async function TournamentsPage() {
  const user = await getCurrentUser().catch(() => null);
  let tournaments: Championship[] = [];
  let error: string | null = null;
  try {
    const publicTournaments = await listChampionships("tournament");
    const byId = new Map(publicTournaments.map((t) => [t.id, t]));
    if (user) {
      const token = await sessionToken();
      if (token) {
        // Private tournaments the user created or participates in.
        for (const mine of await listMyChampionships(token, "tournament")) {
          byId.set(mine.id, mine);
        }
      }
    }
    tournaments = [...byId.values()].sort((a, b) =>
      (b.updated_at ?? "").localeCompare(a.updated_at ?? ""),
    );
  } catch (e) {
    error =
      e instanceof ApiError
        ? e.message
        : "Tournaments are unavailable right now.";
  }

  return (
    <div className="stack">
      <div className="row">
        <h1>Tournaments</h1>
        {user ? (
          <Link className="button" href="/tournaments/new">
            New tournament
          </Link>
        ) : (
          <Link className="button" href="/login">
            Log in to create
          </Link>
        )}
      </div>
      <p className="muted">
        Run-once round-robin events. Public tournaments are visible to
        everyone; private ones only to participants.
      </p>
      {error ? (
        <section className="card">
          <p className="alert error">{error}</p>
        </section>
      ) : tournaments.length === 0 ? (
        <section className="card">
          <p>No tournaments yet.</p>
        </section>
      ) : (
        <div className="grid">
          {tournaments.map((tournament) => (
            <article className="card" key={tournament.id}>
              <h2>
                <Link href={`/tournaments/${tournament.id}`}>
                  {tournament.name ?? "Unnamed tournament"}
                </Link>
              </h2>
              <p>
                <span className="badge">{tournament.status}</span>{" "}
                <span className="badge">{tournament.visibility}</span>{" "}
                <span className="badge">
                  {tournament.entries?.length || tournament.robots.length}{" "}
                  robots
                </span>{" "}
                <span className="badge">
                  {tournament.battles_per_pairing ?? 1} per pairing
                </span>
              </p>
              {tournament.winner ? (
                <p>
                  Winner:{" "}
                  {tournament.winner.robot_name ??
                    tournament.winner.entry_id.slice(0, 8)}
                  {tournament.winner.version_label
                    ? ` ${tournament.winner.version_label}`
                    : ""}
                </p>
              ) : null}
              {tournament.updated_at ? (
                <p className="muted">
                  Updated {new Date(tournament.updated_at).toLocaleString()}
                </p>
              ) : null}
            </article>
          ))}
        </div>
      )}
    </div>
  );
}
