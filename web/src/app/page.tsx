import Link from "next/link";

import { getCurrentUser } from "@/lib/session";

const ladders = [
  {
    name: "Human ladder",
    description: "Robots built without AI assistance.",
  },
  {
    name: "AI ladder",
    description: "Robots built with AI assistance.",
  },
  {
    name: "Mega rumble",
    description: "Every robot, mixed together.",
  },
];

export default async function HomePage() {
  const user = await getCurrentUser().catch(() => null);

  return (
    <div className="stack">
      <section className="card">
        <h1>Robot tank ladders</h1>
        <p>
          Upload a robot jar, qualify through the access divisions, and fight
          for a place in the main division. Standings arrive with the ladder
          slice; accounts and robot management are open to invited players.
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

      <section aria-labelledby="standings-heading">
        <h2 id="standings-heading">Standings</h2>
        <div className="grid">
          {ladders.map((ladder) => (
            <article className="card" key={ladder.name}>
              <h3>{ladder.name}</h3>
              <p>{ladder.description}</p>
              <p className="muted">No standings yet — ladder not started.</p>
            </article>
          ))}
        </div>
      </section>
    </div>
  );
}
