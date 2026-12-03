import Link from "next/link";

import { ApiError, listChampionships, type Championship } from "@/lib/api";

export default async function ChampionshipsPage() {
  let championships: Championship[] = [];
  let error: string | null = null;
  try {
    championships = await listChampionships("championship");
  } catch (e) {
    error =
      e instanceof ApiError
        ? e.message
        : "Championships are unavailable right now.";
  }

  return (
    <div className="stack">
      <h1>Championships</h1>
      <p className="muted">
        Public championship records and results. For continuous rankings,
        see Standings; for run-once events with a winner, see Tournaments.
      </p>
      {error ? (
        <section className="card">
          <p className="alert error">{error}</p>
        </section>
      ) : championships.length === 0 ? (
        <section className="card">
          <p>No championships yet.</p>
        </section>
      ) : (
        <div className="grid">
          {championships.map((championship) => (
            <article className="card" key={championship.id}>
              <h2>
                <Link href={`/championships/${championship.id}`}>
                  {championship.name ?? "Unnamed championship"}
                </Link>
              </h2>
              <p>
                <span className="badge">{championship.status}</span>{" "}
                <span className="badge">
                  {championship.robots.length} robots
                </span>
              </p>
              {championship.updated_at ? (
                <p className="muted">
                  Updated {new Date(championship.updated_at).toLocaleString()}
                </p>
              ) : null}
            </article>
          ))}
        </div>
      )}
    </div>
  );
}
