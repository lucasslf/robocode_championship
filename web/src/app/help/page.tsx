import type { Metadata } from "next";
import Link from "next/link";

import { registrationInviteRequired } from "@/lib/api";

export const metadata: Metadata = { title: "Help" };

export default async function HelpPage() {
  const inviteRequired = await registrationInviteRequired();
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
            {inviteRequired
              ? "Register with an invite code, then log in."
              : "Register an account, then log in."}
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
            robot with lower raw APS. Robots with no battles yet are
            unranked.
          </li>
          <li>
            <strong>Pairings</strong> counts distinct division opponents
            faced, out of the other robots in the division (battles
            against the other division do not count toward pairings);
            <strong> battles</strong> counts individual counted battles
            in the ladder.
          </li>
          <li>
            <strong>Provisional</strong> means provisional until faced at
            least half of division opponents; below that threshold its
            rank is still mostly the coverage adjustment.
          </li>
          <li>
            <strong>Access division</strong> is the qualifying pool.
            <strong> Main division</strong> is capped, with periodic
            promotion and relegation.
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
