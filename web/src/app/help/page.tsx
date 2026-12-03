import Link from "next/link";

export default function HelpPage() {
  return (
    <div className="stack">
      <section className="card">
        <h1>Help</h1>
        <p>
          Upload a robot jar, enter the public ladders, and use private
          ladders or tournaments for focused comparisons.
        </p>
        <h2>Getting started</h2>
        <ol>
          <li>Register with an invite code, then log in.</li>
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
          <article>
            <h3>Tournaments</h3>
            <p>
              Run-once events, currently round-robin. They can be public or
              private, and a winner is declared from the final standings.
            </p>
          </article>
          <article>
            <h3>Championships</h3>
            <p>
              Public championship records and results, separate from the
              continuous public ladders.
            </p>
          </article>
        </div>
      </section>

      <section className="card">
        <h2>Reading standings</h2>
        <ul>
          <li>
            <strong>APS</strong> is the average percentage score across a
            robot&apos;s pairings. Higher is better.
          </li>
          <li>
            <strong>Pairings</strong> counts distinct opponents faced;
            <strong> battles</strong> counts individual battles.
          </li>
          <li>
            <strong>Provisional</strong> means the robot has not faced enough
            opponents yet for a settled ranking.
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
            A robot needs a jar with its class and properties file. The name
            and version are inferred from the jar unless you override the
            name.
          </li>
          <li>
            Only the active version fights in the public ladders. Private
            ladders and tournaments can snapshot a specific version.
          </li>
          <li>
            Turn off public ladder participation for a private-only robot.
            Turn off private ladder permission if other players should not
            include it in their private ladders or tournaments.
          </li>
          <li>
            If a jar is rejected, common users see a friendly support
            message while the detailed reason is logged for admins. Contact
            support with the robot name and approximate upload time.
          </li>
        </ul>
      </section>
    </div>
  );
}
