import type { Metadata } from "next";
import Link from "next/link";

import { EmptyState, ErrorState } from "@/components/PageState";
import { ApiError, listMyChampionships, type Championship } from "@/lib/api";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "My private ladders" };

export default async function LaddersPage() {
  const { token } = await requireUser("/ladders");
  let ladders: Championship[] = [];
  let error: string | null = null;
  try {
    ladders = await listMyChampionships(token);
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
        <ErrorState actionHref="/ladders" title={error}>
          Your private ladders could not be loaded.
        </ErrorState>
      ) : ladders.length === 0 ? (
        <section className="card">
          <EmptyState
            actionHref="/ladders/new"
            actionLabel="Create a private ladder"
            title="No private ladders yet."
          >
            Create one to compare a fixed set of robots privately.
          </EmptyState>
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
