import type { Metadata } from "next";
import Link from "next/link";

import { ErrorState } from "@/components/PageState";
import { StandingsExplorer } from "@/components/StandingsExplorer";
import { ApiError, getPublicLadders, type PublicLadders } from "@/lib/api";
import { getCurrentUser } from "@/lib/session";

export const metadata: Metadata = { title: "Standings" };

export default async function HomePage() {
  const user = await getCurrentUser().catch(() => null);
  let publicLadders: PublicLadders | null = null;
  let error: string | null = null;
  try {
    publicLadders = await getPublicLadders();
  } catch (e) {
    error =
      e instanceof ApiError
        ? e.message
        : "Standings are unavailable right now.";
  }

  return (
    <div className="stack">
      <section className="card">
        <h1>Robot tank ladders</h1>
        <p>
          Upload a robot jar, qualify through the access division, and fight
          for a place in the main division. Human-built and AI-built robots
          have their own ladders, and every robot meets in the mega rumble.
        </p>
        <p className="tip">
          New here? Start with <Link href="/help">Help</Link> for the
          difference between public and private ladders.
        </p>
        {user ? (
          <Link className="button" href="/robots">
            Go to my robots
          </Link>
        ) : (
          <p>
            <Link className="button" href="/login">
              Log in
            </Link>{" "}
            <Link href="/register">Register with an invite code</Link>
          </p>
        )}
      </section>

      <section aria-labelledby="standings-heading" className="stack">
        <h2 id="standings-heading">Standings</h2>
        {error ? (
          <ErrorState title={error}>
            Standings could not be loaded. Reload to try again, or read how
            ladders work while the service recovers.
          </ErrorState>
        ) : publicLadders ? (
          <>
            <p className="muted">
              Main division capped at {publicLadders.config.main_cap} robots;
              promotion every {publicLadders.config.promotion_interval_days}{" "}
              days. Access battles run {publicLadders.config.access_rounds}{" "}
              rounds, main battles {publicLadders.config.main_rounds}.
            </p>
            <StandingsExplorer
              currentUserId={user?.id ?? null}
              ladders={publicLadders.ladders}
            />
          </>
        ) : null}
      </section>
    </div>
  );
}
