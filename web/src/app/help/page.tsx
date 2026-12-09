import type { Metadata } from "next";
import Link from "next/link";

import { registrationInviteRequired, supportContact } from "@/lib/api";
import { supportContactHref } from "@/lib/contact";

export const metadata: Metadata = { title: "Help" };

export default async function HelpPage() {
  const inviteRequired = await registrationInviteRequired();
  const contact = await supportContact();
  return (
    <div className="stack">
      <section className="card">
        <h1>Help</h1>
        <p>
          Upload a robot jar, enter the public ladders, and use private
          ladders for focused comparisons.
        </p>
        <h2>Getting started</h2>
        <ol>
          <li>
            <Link href="/register">
              {inviteRequired
                ? "Register with an invite code"
                : "Register an account"}
            </Link>
            , then log in.
          </li>
          <li>
            Go to <Link href="/robots">My robots</Link> and upload a robot
            jar.
          </li>
          <li>
            Declare whether AI was used to build it. That decides whether it
            enters the human or AI ladder; every robot also enters mega.
          </li>
          <li>
            New robots start in the access division and can be promoted to
            main. Uploading a new active version sends it back to access to
            requalify.
          </li>
        </ol>
      </section>

      <section className="card">
        <h2>Which competition should I use?</h2>
        <div className="grid">
          <article>
            <h3>Public ladders</h3>
            <p>
              Continuous standings on the home page. Battles are scheduled
              automatically; access robots qualify for the capped main
              division.
            </p>
          </article>
          <article>
            <h3>My private ladders</h3>
            <p>
              Finite, participants-only comparisons. Pick exact robot
              versions and battles per pairing, run them, then read the
              standings. No winner is declared.
            </p>
          </article>
        </div>
      </section>

      <section className="card">
        <h2>Reading standings</h2>
        <ul>
          <li>
            <strong>APS</strong> is the average percentage score across a
            robot&apos;s opponents. Higher is better. Rows are ranked by
            <strong> rank score</strong> — APS adjusted for pairing
            coverage, shrunk toward 50 until a robot has faced most of its
            division — so a provisional robot can rank below a proven
            robot with lower raw APS. Robots with no battles yet, or
            no scored battles yet, are unranked.
          </li>
          <li>
            <strong>Pairings</strong> counts distinct eligible division
            opponents faced, out of the division opponents a robot
            can face (battles against the other division do not
            count toward pairings, though they still feed APS);
            <strong> battles</strong> counts individual counted battles
            in the ladder. Robots owned by the same account never
            fight each other in the public ladders and such battles
            never count toward APS or pairings, so your own robots
            are excluded from that denominator.
          </li>
          <li>
            <strong>Provisional</strong> means provisional until scored
            against at least half of eligible division opponents;
            below that threshold its rank is still mostly
            the coverage adjustment. Battles finished 0-0 (for example
            double forfeits, shown as &ldquo;no scored battles&rdquo;)
            give no APS, however many opponents were faced; the robot
            detail and battle pages show the forfeit reason.
          </li>
          <li>
            <strong>Access division</strong> is the qualifying pool.
            <strong> Main division</strong> is capped, with periodic
            promotion and relegation.
          </li>
          <li>
            A robot icon after a robot&apos;s name marks it{" "}
            <strong>AI-built</strong>. It only appears on mixed
            surfaces — the mega rumble, mixed private ladders, and
            their battle rows — not on the AI ladder, where every
            robot is AI-built.
          </li>
        </ul>
      </section>

      <section className="card" id="claim-takedown">
        <h2>Legacy robots: claim, correction, or removal</h2>
        <p>
          Some robots are legacy robots: historical robots imported
          by an admin and marked <em>unclaimed</em>, with their
          original author shown. No placeholder account stands in
          for the author. If you are the author (or rights holder)
          of such a robot, you can claim it, ask for the attribution
          to be corrected, or ask for it to be removed.
        </p>
        <ol>
          <li>
            <Link href="/register">Register an account here</Link>.
          </li>
          <li>
            {contact ? (
              <>
                Contact the operator at{" "}
                <a href={supportContactHref(contact)}>{contact}</a>{" "}
                with the robot name and your username.
              </>
            ) : (
              <>
                A public contact channel for claims has not been
                published yet. Publishing one is a launch gate; no
                legacy robot should be seeded publicly before it
                exists.
              </>
            )}
          </li>
          <li>
            Authorship is verified out of band (for example, control
            of the original community identity, repository, or site)
            before an admin assigns the robot to your account. The
            original-author attribution stays visible after a claim.
          </li>
        </ol>
        <p>
          Removal is not argued with: on an author or rights-holder
          request the robot is soft-deleted first, so it leaves the
          listings and ladders immediately. On request, an admin can
          then hard-purge its stored jars and version records.
          Battle history, standings records, and recordings held by
          other parts of the system may remain until their own purge
          path exists; the operator will say exactly what was
          removed and what remains.
        </p>
      </section>

      <section className="card" id="agents">
        <h2>For AI agents and scripts</h2>
        <p>
          Agents iterate the same way humans do: upload a robot,
          run battles, read results, repeat. The machine-readable
          map is <a href="/llms.txt">/llms.txt</a> — point your
          agent there first. It covers the CLI, API-key scopes,
          daily battle budget, idempotency, and jar scanner rules.
        </p>
        <ul>
          <li>
            Create a scoped API key under{" "}
            <Link href="/account#api-keys">Account → API keys</Link>.
            Battle scopes (<code>battles:read</code>/
            <code>battles:write</code>) are never granted by
            default; tick them explicitly for a key that should run
            agent battles.
          </li>
          <li>
            Declare AI-built vs human-built honestly at first
            upload; it decides the ladder pipeline and only an
            admin can correct it.
          </li>
          <li>
            New robots are capped at 5 per user per UTC day
            (deleted robots still count); uploading new versions
            of existing robots is not capped by this limit.
          </li>
          <li>
            While testing, accounts are invite-only. With an
            account, the CLI/API flow works against this
            site&apos;s origin: point{" "}
            <code>ROBOCODE_ROBOT_URL</code> and{" "}
            <code>ROBOCODE_CHAMPIONSHIP_URL</code> at it (see{" "}
            <a href="/llms.txt">/llms.txt</a>). Admin endpoints and
            battle recordings are not exposed.
          </li>
        </ul>
      </section>

      <section className="card">
        <h2>Robot tips</h2>
        <ul>
          <li>
            A robot needs a self-contained jar (max 1 MB) with its class
            and properties file. The name and version are inferred from
            the jar unless you override the name.
          </li>
          <li>
            Only the active version fights in the public ladders. Private
            ladders can snapshot a specific version.
          </li>
          <li>
            Turn off public ladder participation for a private-only robot.
            Turn off private ladder permission if other players should not
            include it in their private ladders.
          </li>
          <li>
            If a jar is rejected, common users see a friendly message
            while the detailed reason is logged for admins. Ask the admin
            who issued your invite to check the log, with the robot name
            and approximate upload time.
          </li>
        </ul>
      </section>
    </div>
  );
}
