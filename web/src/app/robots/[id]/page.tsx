import Link from "next/link";
import { notFound } from "next/navigation";

import { ResponsiveTable } from "@/components/ResponsiveTable";
import { SettingsForm, VersionForm } from "@/components/RobotForms";
import { SubmitButton } from "@/components/SubmitButton";
import { ApiError, getRobot, listVersions } from "@/lib/api";
import { getCurrentUser } from "@/lib/session";

import { activateVersionAction, deleteRobotAction } from "../../actions";

export default async function RobotPage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ error?: string; saved?: string }>;
}) {
  const { id } = await params;
  const { error, saved } = await searchParams;
  const user = await getCurrentUser().catch(() => null);

  let robot;
  let versions;
  try {
    [robot, versions] = await Promise.all([getRobot(id), listVersions(id)]);
  } catch (caught) {
    if (caught instanceof ApiError && caught.status === 404) {
      notFound();
    }
    throw caught;
  }

  const canManage =
    user !== null && (user.role === "admin" || robot.owner_id === user.id);

  return (
    <div className="stack">
      <p>
        <Link href={user ? "/robots" : "/"}>← Back</Link>
      </p>
      <section className="card">
        <h1>{robot.name}</h1>
        <p>
          <span className="badge">
            {robot.ai_built ? "AI-built" : "Human-built"}
          </span>{" "}
          <span className="badge">
            {robot.ladder_participation ? "In ladder system" : "Private only"}
          </span>{" "}
          <span className="badge">
            {robot.private_ladder_allowed
              ? "Private ladders allowed"
              : "Private ladders not allowed"}
          </span>
        </p>
        <p className="muted">
          Active version: {robot.active_version?.version_label ?? "none"}
          {robot.active_version?.classname
            ? ` (${robot.active_version.classname})`
            : ""}
        </p>
        {error ? <p className="alert error" role="alert">{error}</p> : null}
        {saved ? <p className="alert success" role="status">Saved.</p> : null}
      </section>

      <section className="card">
        <h2>Versions</h2>
        {versions.length === 0 ? (
          <p className="muted">No versions.</p>
        ) : (
          <ResponsiveTable label="Robot versions">
          <table>
            <thead>
              <tr>
                <th scope="col">Version</th>
                <th scope="col">Class</th>
                <th scope="col">Uploaded</th>
                <th scope="col">Status</th>
                {canManage ? <th scope="col">Action</th> : null}
              </tr>
            </thead>
            <tbody>
              {versions.map((version) => (
                <tr key={version.id}>
                  <td>{version.version_label ?? "—"}</td>
                  <td>{version.classname ?? "—"}</td>
                  <td>{version.created_at?.slice(0, 10) ?? "—"}</td>
                  <td>{version.is_active ? "Active" : "Inactive"}</td>
                  {canManage ? (
                    <td>
                      {version.is_active ? null : (
                        <form
                          action={activateVersionAction.bind(
                            null,
                            robot.id,
                            version.id,
                          )}
                        >
                          <SubmitButton
                            className="button secondary"
                            pendingLabel="Activating…"
                          >
                            Activate
                          </SubmitButton>
                        </form>
                      )}
                    </td>
                  ) : null}
                </tr>
              ))}
            </tbody>
          </table>
          </ResponsiveTable>
        )}

        {canManage ? (
          <>
            <h3>Upload new version</h3>
            <VersionForm robotId={robot.id} />
          </>
        ) : null}
      </section>

      {canManage ? (
        <>
          <section className="card">
            <h2>Settings</h2>
            <SettingsForm
              ladderParticipation={robot.ladder_participation}
              name={robot.name}
              privateLadderAllowed={robot.private_ladder_allowed}
              robotId={robot.id}
            />
          </section>

          <section className="card">
            <h2>Delete robot</h2>
            <p className="muted">
              Soft delete: the robot disappears from listings, while its
              history is kept.
            </p>
            <details>
              <summary>Delete this robot…</summary>
              <form action={deleteRobotAction.bind(null, robot.id)}>
                <p>Are you sure?</p>
                <SubmitButton className="button danger" pendingLabel="Deleting…">
                  Delete robot
                </SubmitButton>
              </form>
            </details>
          </section>
        </>
      ) : null}
    </div>
  );
}
