import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { AdminInviteForm } from "@/components/AdminInviteForm";
import { AdminPasswordResetForm } from "@/components/AdminPasswordResetForm";
import { ResponsiveTable } from "@/components/ResponsiveTable";
import { SubmitButton } from "@/components/SubmitButton";
import {
  ApiError,
  listAdminChampionships,
  listAdminInvites,
  listAdminRobots,
  listAdminUsers,
} from "@/lib/api";
import { attributionLabel } from "@/lib/attribution";
import { errorMessageForCode } from "@/lib/error-codes";
import { getCurrentUser, sessionToken } from "@/lib/session";

import {
  deactivateUserAction,
  deleteAdminRobotAction,
  purgeAdminRobotAction,
  deleteChampionshipAction,
  reactivateUserAction,
  revokeInviteAction,
} from "../actions";

export const metadata: Metadata = { title: "Admin" };

const SAVED_MESSAGES: Record<string, string> = {
  "1": "Done.",
  "user-deactivated": "User deactivated; their robots were soft-deleted and API keys revoked.",
  "user-reactivated": "User reactivated. Login is restored; deleted robots and revoked keys are not.",
  "robot-deleted": "Robot soft-deleted. History is kept; it left listings and ladders.",
  "robot-purged": "Robot hard-purged from robot-service.",
  "ladder-deleted": "Private ladder deleted.",
  "invite-revoked": "Invite code removed.",
};

function ConfirmDelete({
  label,
  warning,
  action,
}: {
  label: string;
  warning: string;
  action: (formData: FormData) => Promise<void>;
}) {
  return (
    <details>
      <summary>{label}…</summary>
      <form action={action} className="stack">
        <p className="muted">{warning}</p>
        <label className="checkbox">
          <input name="confirm" required type="checkbox" />
          I understand — do it.
        </label>
        <SubmitButton className="button danger" pendingLabel="Working…">
          {label}
        </SubmitButton>
      </form>
    </details>
  );
}

function PurgeRobotForm({
  robotId,
  robotName,
}: {
  robotId: string;
  robotName: string;
}) {
  return (
    <details>
      <summary>Hard purge…</summary>
      <form
        action={purgeAdminRobotAction.bind(null, robotId)}
        className="stack"
      >
        <p className="muted">
          Irreversible takedown purge: removes this soft-deleted
          robot&apos;s row, version records, and stored jars from
          robot-service. Standings/results and battle recordings
          elsewhere are not purged. Type the exact robot name and
          give a reason (logged).
        </p>
        <label>
          Robot name
          <input
            autoComplete="off"
            name="confirm_robot_name"
            placeholder={robotName}
            required
            type="text"
          />
        </label>
        <label>
          Reason
          <input
            maxLength={200}
            name="reason"
            placeholder="author takedown request"
            required
            type="text"
          />
        </label>
        <label className="checkbox">
          <input name="confirm" required type="checkbox" />
          I understand — purge it.
        </label>
        <SubmitButton className="button danger" pendingLabel="Purging…">
          Hard purge robot
        </SubmitButton>
      </form>
    </details>
  );
}

export default async function AdminPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string; saved?: string }>;
}) {
  const { error, saved } = await searchParams;
  const errorText = errorMessageForCode(error);
  const user = await getCurrentUser().catch(() => null);
  // Admin-only page: everyone else gets a 404, and the nav link is
  // only rendered for admins. Backend endpoints re-check the role.
  if (!user || user.role !== "admin") {
    notFound();
  }
  const token = await sessionToken();
  if (!token) {
    notFound();
  }

  // Each section loads independently: one backend being down (say
  // championship-service) must not block unrelated janitor work
  // like issuing invites or resetting a password.
  const [usersResult, robotsResult, championshipsResult, invitesResult] =
    await Promise.allSettled([
      listAdminUsers(token),
      listAdminRobots(token),
      listAdminChampionships(token),
      listAdminInvites(token),
    ]);
  if (
    usersResult.status === "rejected" &&
    usersResult.reason instanceof ApiError &&
    usersResult.reason.status === 403
  ) {
    notFound();
  }
  const users = usersResult.status === "fulfilled" ? usersResult.value : null;
  const robots = robotsResult.status === "fulfilled" ? robotsResult.value : null;
  const championships =
    championshipsResult.status === "fulfilled" ? championshipsResult.value : null;
  const invites = invitesResult.status === "fulfilled" ? invitesResult.value : null;

  return (
    <div className="stack">
      <h1>Admin</h1>
      <p className="muted">
        Janitor work: deactivate users, reset passwords, delete
        robots, clean up stale private ladders, and issue invite
        codes.
      </p>
      <p className="row-actions">
        <a href="#admin-users">Users{users ? ` (${users.length})` : ""}</a>{" "}
        <a href="#admin-robots">Robots{robots ? ` (${robots.length})` : ""}</a>{" "}
        <a href="#admin-ladders">
          Private ladders{championships ? ` (${championships.length})` : ""}
        </a>{" "}
        <a href="#admin-invites">Invite codes{invites ? ` (${invites.length})` : ""}</a>
      </p>
      {errorText ? <p className="alert error" role="alert">{errorText}</p> : null}
      {saved && SAVED_MESSAGES[saved] ? (
        <p className="alert success" role="status">{SAVED_MESSAGES[saved]}</p>
      ) : null}

      <section className="card" id="admin-users">
        <h2>Users{users ? ` (${users.length})` : ""}</h2>
        <p className="muted">
          Deactivating keeps the account and battle history, but stops
          login immediately, revokes API keys, and soft-deletes the
          user&apos;s robots. Reactivating restores login only.
        </p>
        {users === null ? (
          <p className="alert error" role="alert">
            Could not load users right now. Other sections below may
            still work; reload to retry.
          </p>
        ) : (
          <ResponsiveTable label="Users">
<table>
          <thead>
            <tr>
              <th scope="col">Username</th>
              <th scope="col">Role</th>
              <th scope="col">Status</th>
              <th scope="col">Robots</th>
              <th scope="col">API keys</th>
              <th scope="col">Joined</th>
              <th scope="col">Action</th>
            </tr>
          </thead>
          <tbody>
            {users.map((listed) => (
              <tr key={listed.id}>
                <td>{listed.username}</td>
                <td>{listed.role}</td>
                <td>{listed.is_active ? "Active" : "Deactivated"}</td>
                <td>{listed.robot_count}</td>
                <td>{listed.active_api_key_count}</td>
                <td>{listed.created_at?.slice(0, 10) ?? "—"}</td>
                <td>
                  {listed.is_active ? (
                    <AdminPasswordResetForm userId={listed.id} />
                  ) : null}
                  {listed.id === user.id ? (
                    <span className="muted">You</span>
                  ) : listed.is_active ? (
                    <ConfirmDelete
                      action={deactivateUserAction.bind(null, listed.id)}
                      label="Deactivate user"
                      warning={`Deactivate ${listed.username}? Their robots will be soft-deleted and API keys revoked.`}
                    />
                  ) : (
                    <form action={reactivateUserAction.bind(null, listed.id)}>
                      <SubmitButton
                        className="button secondary"
                        pendingLabel="Reactivating…"
                      >
                        Reactivate
                      </SubmitButton>
                    </form>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
          </ResponsiveTable>
        )}
      </section>

      <section className="card" id="admin-robots">
        <h2>Robots{robots ? ` (${robots.length})` : ""}</h2>
        {robots === null ? (
          <p className="alert error" role="alert">
            Could not load robots right now. Other sections may still
            work; reload to retry.
          </p>
        ) : robots.length === 0 ? (
          <p className="muted">No robots.</p>
        ) : (
          <ResponsiveTable label="Robots">
<table>
            <thead>
              <tr>
                <th scope="col">Name</th>
                <th scope="col">Owner / author</th>
                <th scope="col">Built</th>
                <th scope="col">Status</th>
                <th scope="col">Action</th>
              </tr>
            </thead>
            <tbody>
              {robots.map((robot) => (
                <tr key={robot.id}>
                  <td>
                    {robot.deleted_at ? (
                      robot.name
                    ) : (
                      <Link href={`/robots/${robot.id}`}>{robot.name}</Link>
                    )}
                  </td>
                  <td>{attributionLabel(robot)}</td>
                  <td>{robot.ai_built ? "AI" : "Human"}</td>
                  <td>{robot.deleted_at ? "Deleted" : "Live"}</td>
                  <td>
                    {robot.deleted_at ? (
                      <PurgeRobotForm
                        robotId={robot.id}
                        robotName={robot.name}
                      />
                    ) : (
                      <ConfirmDelete
                        action={deleteAdminRobotAction.bind(null, robot.id)}
                        label="Delete robot"
                        warning={`Soft-delete ${robot.name}? History is kept; it leaves listings and ladders.`}
                      />
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
</ResponsiveTable>
        )}
      </section>

      <section className="card" id="admin-ladders">
        <h2>Private ladders{championships ? ` (${championships.length})` : ""}</h2>
        {championships === null ? (
          <p className="alert error" role="alert">
            Could not load private ladders right now. Other sections
            may still work; reload to retry.
          </p>
        ) : championships.length === 0 ? (
          <p className="muted">None yet.</p>
        ) : (
          <ResponsiveTable label="Private ladders">
<table>
            <thead>
              <tr>
                <th scope="col">Name</th>
                <th scope="col">Visibility</th>
                <th scope="col">Status</th>
                <th scope="col">Updated</th>
                <th scope="col">Action</th>
              </tr>
            </thead>
            <tbody>
              {championships.map((championship) => (
                <tr key={championship.id}>
                  <td>
                    <Link href={`/ladders/${championship.id}`}>
                      {championship.name ?? "Unnamed"}
                    </Link>
                  </td>
                  <td>{championship.visibility}</td>
                  <td>{championship.status}</td>
                  <td>
                    {championship.updated_at
                      ? new Date(championship.updated_at).toLocaleString()
                      : "—"}
                  </td>
                  <td>
                    <ConfirmDelete
                      action={deleteChampionshipAction.bind(
                        null,
                        championship.id,
                      )}
                      label="Delete"
                      warning={`Delete ${championship.name ?? "this entry"}? It disappears from listings.`}
                    />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
</ResponsiveTable>
        )}
      </section>

      <section className="card" id="admin-invites">
        <h2>Invite codes{invites ? ` (${invites.length})` : ""}</h2>
        <AdminInviteForm />
        {invites === null ? (
          <p className="alert error" role="alert">
            Could not load existing invite codes right now. Creating
            a new code above may still work; reload to retry.
          </p>
        ) : invites.length === 0 ? (
          <p className="muted">No invite codes yet.</p>
        ) : (
          <ResponsiveTable label="Invite codes">
<table>
            <thead>
              <tr>
                <th scope="col">Status</th>
                <th scope="col">Created by</th>
                <th scope="col">Used by</th>
                <th scope="col">Created</th>
                <th scope="col">Expires</th>
                <th scope="col">Action</th>
              </tr>
            </thead>
            <tbody>
              {invites.map((invite) => (
                <tr key={invite.id}>
                  <td>{invite.status}</td>
                  <td>{invite.created_by ?? "—"}</td>
                  <td>{invite.used_by ?? "—"}</td>
                  <td>{invite.created_at?.slice(0, 10) ?? "—"}</td>
                  <td>{invite.expires_at?.slice(0, 10) ?? "Never"}</td>
                  <td>
                    {invite.status === "used" ? (
                      <span className="muted">—</span>
                    ) : (
                      <ConfirmDelete
                        action={revokeInviteAction.bind(null, invite.id)}
                        label={
                          invite.status === "expired"
                            ? "Delete expired invite"
                            : "Revoke invite"
                        }
                        warning={
                          invite.status === "expired"
                            ? "Delete this expired invite code?"
                            : "Revoke this unused invite code? It will stop working immediately."
                        }
                      />
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
</ResponsiveTable>
        )}
      </section>
    </div>
  );
}
