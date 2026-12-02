import { listRobots, listVersions, type Robot, type RobotVersion } from "@/lib/api";

type RobotWithVersions = { robot: Robot; versions: RobotVersion[] };

/** Robot-version picker shared by private ladder and tournament
 * creation: own robots any version, other people's only where the
 * owner allows private ladder/tournament participation. */
export async function EntryPicker({
  userId,
  participationLabel,
}: {
  userId: string;
  participationLabel: string;
}) {
  const robots = await listRobots();
  const withVersions: RobotWithVersions[] = await Promise.all(
    robots.map(async (robot) => ({
      robot,
      versions: await listVersions(robot.id).catch(() => []),
    })),
  );
  const own = withVersions.filter(({ robot }) => robot.owner_id === userId);
  const others = withVersions.filter(({ robot }) => robot.owner_id !== userId);

  const picker = (items: RobotWithVersions[], heading: string) => (
    <fieldset className="stack">
      <legend>{heading}</legend>
      {items.length === 0 ? (
        <p className="muted">None.</p>
      ) : (
        items.map(({ robot, versions }) => {
          const allowed =
            robot.owner_id === userId || robot.private_ladder_allowed;
          return (
            <div className="card" key={robot.id}>
              <strong>{robot.name}</strong>{" "}
              <span className="badge">
                {robot.ai_built ? "AI-built" : "Human-built"}
              </span>
              {!allowed ? (
                <p className="muted">
                  Owner does not allow {participationLabel} participation.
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
    <>
      {picker(own, "Your robots")}
      {picker(others, "Other people's robots")}
    </>
  );
}
