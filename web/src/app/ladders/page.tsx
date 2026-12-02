import Link from "next/link";

import { ApiError, listMyChampionships, type Championship } from "@/lib/api";
import { requireUser } from "@/lib/session";

export default async function LaddersPage() {
  const { token } = await requireUser();
  let ladders: Championship[] = [];
  let error: string | null = null;
  try {
    ladders = (await listMyChampionships(token)).filter(
      (championship) =>
        championship.visibility === "private" &&
        championship.kind !== "tournament",
    );
  } catch (e) {
    error =
      e instanceof ApiError ? e.message : "Ladders are unavailable right now.";
  }

  return (
    <div className="stack">
      <div className="row">
        <h1>My private ladders</h1>
        <Link className="button" href="/ladders/new">
          New private ladder
        </Link>
      </div>
      <p className="muted">
        Finite ladders you created or participate in. Only participants can
        see them.
      </p>
      {error ? (
        <section className="card">
          <p className="alert error">{error}</p>
        </section>
      ) : ladders.length === 0 ? (
        <section className="card">
          <p>No private ladders yet.</p>
        </section>
      ) : (
        <div className="grid">
          {ladders.map((ladder) => (
            <article className="card" key={ladder.id}>
              <h2>
                <Link href={`/ladders/${ladder.id}`}>
                  {ladder.name ?? "Unnamed ladder"}
                </Link>
              </h2>
              <p>
                <span className="badge">{ladder.status}</span>{" "}
                <span className="badge">
                  {ladder.entries?.length || ladder.robots.length} robots
                </span>{" "}
                <span className="badge">
                  {ladder.battles_per_pairing ?? 1} per pairing
                </span>
              </p>
              {ladder.updated_at ? (
                <p className="muted">
                  Updated {new Date(ladder.updated_at).toLocaleString()}
                </p>
              ) : null}
            </article>
          ))}
        </div>
      )}
    </div>
  );
}
