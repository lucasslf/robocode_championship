import type { Metadata } from "next";
import Link from "next/link";

import { DonationsCard } from "@/components/DonationsCard";
import { ErrorState } from "@/components/PageState";
import { StandingsExplorer } from "@/components/StandingsExplorer";
import {
  ApiError,
  getPublicLadders,
  registrationInviteRequired,
  type PublicLadders,
} from "@/lib/api";
import { donationsUrlFromEnv } from "@/lib/donations";
import { formatUtc } from "@/lib/format-time";
import { registerLinkLabel } from "@/lib/registration";
import { getCurrentUser } from "@/lib/session";

export const metadata: Metadata = { title: "Standings" };

export default async function HomePage({
  searchParams,
}: {
  searchParams: Promise<{ ladder?: string; q?: string; mine?: string }>;
}) {
  const query = await searchParams;
  const user = await getCurrentUser().catch(() => null);
  const inviteRequired = user ? true : await registrationInviteRequired();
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
      <section className="card hero">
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
        <p className="hero-actions">
          {user ? (
            <Link className="button" href="/robots">
              Go to my robots
            </Link>
          ) : (
            <>
              <Link className="button" href="/register">
                {registerLinkLabel(inviteRequired)}
              </Link>
              <Link className="button secondary" href="/login">
                Log in
              </Link>
            </>
          )}
        </p>
        {!user && (
          <p className="tip">
            {inviteRequired
              ? "You will need an invite code to register, and a "
              : "You will need a "}
            self-contained robot jar (max 1 MB) to upload.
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
            <p className="muted standings-meta">
              Main division capped at {publicLadders.config.main_cap} robots;
              promotion every {publicLadders.config.promotion_interval_days}{" "}
              days ({publicLadders.config.promotion_count} robot
              {publicLadders.config.promotion_count === 1 ? "" : "s"} per
              cycle). Access battles run{" "}
              {publicLadders.config.access_rounds} rounds, main battles{" "}
              {publicLadders.config.main_rounds}.
            </p>
            <p className="standings-meta">
              {formatUtc(publicLadders.next_promotion_at) ? (
                <>
                  <strong>
                    Next promotion:{" "}
                    {formatUtc(publicLadders.next_promotion_at)}
                  </strong>
                  {new Date(
                    publicLadders.next_promotion_at as string,
                  ).getTime() <= Date.now()
                    ? " (due now; runs on the next scheduler tick)"
                    : ""}
                  {formatUtc(publicLadders.last_promotion_at)
                    ? ` · last promotion ${formatUtc(publicLadders.last_promotion_at)}`
                    : ""}
                  .
                </>
              ) : (
                "No promotion has run yet; the promotion clock starts at the first scheduler check."
              )}
            </p>
            <p className="muted standings-meta">
              {formatUtc(publicLadders.last_schedule_at)
                ? `Standings updated ${formatUtc(publicLadders.last_schedule_at)}.`
                : "No battles scheduled yet."}
            </p>
            <StandingsExplorer
              currentUserId={user?.id ?? null}
              ladders={publicLadders.ladders}
              initialLadder={query.ladder}
              initialQuery={query.q ?? ""}
              initialMineOnly={query.mine === "1"}
            />
          </>
        ) : null}
      </section>

      {/* Hidden until DONATIONS_URL is set (lib/donations.ts). */}
      <DonationsCard url={donationsUrlFromEnv(process.env.DONATIONS_URL)} />
    </div>
  );
}
