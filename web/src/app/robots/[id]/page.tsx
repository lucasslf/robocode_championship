import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { AuthorMarkdownForm } from "@/components/AuthorMarkdownForm";
import { Markdown } from "@/components/Markdown";
import { ResponsiveTable } from "@/components/ResponsiveTable";
import { RobotLadderStatus } from "@/components/RobotLadderStatus";
import { SettingsForm, VersionForm } from "@/components/RobotForms";
import { SubmitButton } from "@/components/SubmitButton";
import {
  ApiError,
  getPublicLadders,
  getRobot,
  listVersions,
  supportContact,
} from "@/lib/api";
import { supportContactHref } from "@/lib/contact";
import { attributionLabel } from "@/lib/attribution";
import { errorMessageForCode } from "@/lib/error-codes";
import { getCurrentUser } from "@/lib/session";

import { activateVersionAction, deleteRobotAction } from "../../actions";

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
  const errorText = errorMessageForCode(error);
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
  const contact = robot.unclaimed ? await supportContact() : null;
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
          Owner / author: {attributionLabel(robot)}
          {robot.unclaimed
            ? " — legacy robot, not yet claimed by its author"
            : ""}
        </p>
        {robot.unclaimed ? (
          <p className="muted">
            Are you the original author? You can claim this robot,
            ask for the attribution to be corrected, or ask for it
            to be removed — see{" "}
            <Link href="/help#claim-takedown">
              legacy robot claims
            </Link>
            {contact ? (
              <>
                {" "}or contact{" "}
                <a href={supportContactHref(contact)}>{contact}</a>
              </>
            ) : (
              " (a public contact channel has not been published yet)"
            )}
            .
          </p>
        ) : null}
        <p className="muted">
          Active version: {robot.active_version?.version_label ?? "none"}
          {robot.active_version?.classname
            ? ` (${robot.active_version.classname})`
            : ""}
        </p>
        {errorText ? <p className="alert error" role="alert">{errorText}</p> : null}
        {saved ? <p className="alert success" role="status">Saved.</p> : null}
        {uploaded ? (
          <p className="alert success" role="status">
            Robot uploaded.{" "}
            {robot.ladder_participation
              ? "It starts in the access division with a provisional ranking; battles are scheduled automatically — watch its status below."
              : "It is private only and will not enter the public ladders unless you enable ladder participation in Settings."}
          </p>
        ) : null}
        {version === "activated" ? (
          <p className="alert success" role="status">
            New version active. Activating a version resets the robot to
            the access division with a fresh record; battles are
            scheduled automatically.
          </p>
        ) : null}
        {version === "inactive" ? (
          <p className="alert success" role="status">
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
            Ranking is provisional until scored against at least half
            of eligible division opponents; rank uses
            coverage-adjusted APS (rank score)
            until coverage grows.
          </p>
        ) : null}
      </section>

      <section className="card">
        <h2>About this robot</h2>
        {robot.author_markdown ? (
          <Markdown source={robot.author_markdown} />
        ) : (
          <p className="muted">
            No author page yet.
            {canManage
              ? " Write one below — design notes, strategy, version history."
              : ""}
          </p>
        )}
        {canManage ? (
          <details>
            <summary>
              {robot.author_markdown ? "Edit author page…" : "Write author page…"}
            </summary>
            <AuthorMarkdownForm
              initialMarkdown={robot.author_markdown ?? ""}
              robotId={robot.id}
            />
          </details>
        ) : null}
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
              aiBuilt={robot.ai_built}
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
