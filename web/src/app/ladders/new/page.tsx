import Link from "next/link";

import { createPrivateLadderAction } from "@/app/actions";
import { listRobots, listVersions, type Robot, type RobotVersion } from "@/lib/api";
import { requireUser } from "@/lib/session";

type RobotWithVersions = { robot: Robot; versions: RobotVersion[] };

export default async function NewLadderPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  const { user } = await requireUser();
  const { error } = await searchParams;
  const robots = await listRobots();
  const withVersions: RobotWithVersions[] = await Promise.all(
    robots.map(async (robot) => ({
      robot,
      versions: await listVersions(robot.id).catch(() => []),
    })),
  );
  const own = withVersions.filter(({ robot }) => robot.owner_id === user.id);
  const others = withVersions.filter(({ robot }) => robot.owner_id !== user.id);

  const picker = (items: RobotWithVersions[], heading: string) => (
    <fieldset className="stack">
      <legend>{heading}</legend>
      {items.length === 0 ? (
        <p className="muted">None.</p>
      ) : (
        items.map(({ robot, versions }) => {
          const allowed =
            robot.owner_id === user.id || robot.private_ladder_allowed;
          return (
            <div className="card" key={robot.id}>
              <strong>{robot.name}</strong>{" "}
              <span className="badge">
                {robot.ai_built ? "AI-built" : "Human-built"}
              </span>
              {!allowed ? (
                <p className="muted">
                  Owner does not allow private ladder participation.
                </p>
              ) : versions.length === 0 ? (
                <p className="muted">No versions.</p>
              ) : (
                versions.map((version) => (
                  <label className="checkbox" key={version.id}>
                    <input
                      type="checkbox"
                      name="entry"
                      value={`${robot.id}:${version.id}`}
                    />{" "}
                    {version.version_label ?? version.id.slice(0, 8)}
                    {version.is_active ? " (active)" : ""}
                  </label>
                ))
              )}
            </div>
          );
        })
      )}
    </fieldset>
  );

  return (
    <div className="stack">
      <p>
        <Link href="/ladders">← My private ladders</Link>
      </p>
      <h1>New private ladder</h1>
      <p className="muted">
        Pick robot versions — your own any version, other people&apos;s only
        where the owner allows it. The ladder runs the chosen number of
        battles per pairing, then stops. Only participants can see it.
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      <form className="stack" action={createPrivateLadderAction}>
        <label>
          Name
          <input name="name" type="text" required maxLength={255} />
        </label>
        <label>
          Battles per pairing (1–10)
          <input
            name="battles_per_pairing"
            type="number"
            min={1}
            max={10}
            defaultValue={1}
            required
          />
        </label>
        {picker(own, "Your robots")}
        {picker(others, "Other people's robots")}
        <button className="button" type="submit">
          Create private ladder
        </button>
      </form>
    </div>
  );
}
