import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { RobotLadderStatus } from "@/components/RobotLadderStatus";
import {
  ApiError,
  getPublicLadders,
  getRobot,
  listVersions,
} from "@/lib/api";
import { getCurrentUser } from "@/lib/session";

import {
  activateVersionAction,
  createVersionAction,
  deleteRobotAction,
  updateRobotAction,
} from "../../actions";

export const metadata: Metadata = { title: "Robot profile" };

export default async function RobotPage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{
    error?: string;
    saved?: string;
    uploaded?: string;
    version?: string;
  }>;
}) {
  const { id } = await params;
  const { error, saved, uploaded, version } = await searchParams;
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

  const ladders = await getPublicLadders().catch(() => null);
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
        {error ? <p className="alert error">{error}</p> : null}
        {saved ? <p className="alert success">Saved.</p> : null}
        {uploaded ? (
          <p className="alert success">
            Robot uploaded.{" "}
            {robot.ladder_participation
              ? "It starts in the access division with a provisional ranking; battles are scheduled automatically — watch its status below."
              : "It is private only and will not enter the public ladders unless you enable ladder participation in Settings."}
          </p>
        ) : null}
        {version === "activated" ? (
          <p className="alert success">
            New version active. Activating a version resets the robot to
            the access division with a fresh record; battles are
            scheduled automatically.
          </p>
        ) : null}
        {version === "inactive" ? (
          <p className="alert success">
            Version uploaded but not active — the current version keeps
            competing. Activating it later resets the robot to the access
            division with a fresh record.
          </p>
        ) : null}
      </section>

      <section className="card">
        <h2>Ladder status</h2>
        <RobotLadderStatus ladders={ladders} robot={robot} />
        {robot.ladder_participation ? (
          <p className="muted">
            Ranking stays provisional until the robot has faced every
            other robot in its division.
          </p>
        ) : null}
      </section>

      <section className="card">
        <h2>Versions</h2>
        {versions.length === 0 ? (
          <p className="muted">No versions.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Version</th>
                <th>Class</th>
                <th>Uploaded</th>
                <th>Status</th>
                {canManage ? <th>Action</th> : null}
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
                          <button className="button secondary" type="submit">
                            Activate
                          </button>
                          <span className="muted">
                            {" "}
                            resets to access division, fresh record
                          </span>
                        </form>
                      )}
                    </td>
                  ) : null}
                </tr>
              ))}
            </tbody>
          </table>
        )}

        {canManage ? (
          <>
            <h3>Upload new version</h3>
            <p className="alert">
              Warning: activating a new version vacates any main-division
              spot and resets the robot to the access division with a
              fresh record. Upload without activating to keep the current
              version competing.
            </p>
            <form
              action={createVersionAction.bind(null, robot.id)}
              className="stack"
            >
              <label>
                Robot jar
                <input accept=".jar" name="file" required type="file" />
              </label>
              <label className="checkbox">
                <input defaultChecked name="activate" type="checkbox" />
                Activate this version immediately
              </label>
              <button className="button" type="submit">
                Upload version
              </button>
            </form>
          </>
        ) : null}
      </section>

      {canManage ? (
        <>
          <section className="card">
            <h2>Settings</h2>
            <form
              action={updateRobotAction.bind(null, robot.id)}
              className="stack"
            >
              <label>
                Name
                <input
                  defaultValue={robot.name}
                  maxLength={64}
                  name="name"
                  required
                  type="text"
                />
              </label>
              <label className="checkbox">
                <input
                  defaultChecked={robot.ladder_participation}
                  name="ladder_participation"
                  type="checkbox"
                />
                Participate in the public ladder system
              </label>
              <p className="muted">
                Turning this off removes the robot from the public
                ladders; turning it back on starts again from the access
                division. The AI-built declaration ({robot.ai_built ? "AI-built" : "human-built"})
                cannot be changed here — only an admin can correct it.
              </p>
              <label className="checkbox">
                <input
                  defaultChecked={robot.private_ladder_allowed}
                  name="private_ladder_allowed"
                  type="checkbox"
                />
                Allow other players to include it in private ladders
              </label>
              <button className="button" type="submit">
                Save settings
              </button>
            </form>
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
                <button className="button danger" type="submit">
                  Delete robot
                </button>
              </form>
            </details>
          </section>
        </>
      ) : null}
    </div>
  );
}
