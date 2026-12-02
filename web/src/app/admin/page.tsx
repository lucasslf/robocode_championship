import Link from "next/link";
import { notFound } from "next/navigation";

import { AdminInviteForm } from "@/components/AdminInviteForm";
import {
  ApiError,
  listAdminChampionships,
  listAdminInvites,
  listAdminRobots,
  listAdminUsers,
} from "@/lib/api";
import { getCurrentUser, sessionToken } from "@/lib/session";

import {
  deactivateUserAction,
  deleteAdminRobotAction,
  deleteChampionshipAction,
  reactivateUserAction,
  revokeInviteAction,
} from "../actions";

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
        <button className="button danger" type="submit">
          {label}
        </button>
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

  let users;
  let robots;
  let championships;
  let invites;
  try {
    [users, robots, championships, invites] = await Promise.all([
      listAdminUsers(token),
      listAdminRobots(token),
      listAdminChampionships(token),
      listAdminInvites(token),
    ]);
  } catch (caught) {
    if (caught instanceof ApiError && caught.status === 403) {
      notFound();
    }
    throw caught;
  }

  return (
    <div className="stack">
      <h1>Admin</h1>
      <p className="muted">
        Janitor work: remove users, delete robots, clean up stale
        championships, ladders, and tournaments.
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      {saved ? <p className="alert success">Done.</p> : null}

      <section className="card">
        <h2>Users</h2>
        <p className="muted">
          Deactivating keeps the account and battle history, but stops
          login immediately, revokes API keys, and soft-deletes the
          user&apos;s robots. Reactivating restores login only.
        </p>
        <table>
          <thead>
            <tr>
              <th>Username</th>
              <th>Role</th>
              <th>Status</th>
              <th>Robots</th>
              <th>API keys</th>
              <th>Joined</th>
              <th>Action</th>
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
                      <button className="button secondary" type="submit">
                        Reactivate
                      </button>
                    </form>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </section>

      <section className="card">
        <h2>Robots</h2>
        {robots.length === 0 ? (
          <p className="muted">No robots.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Owner</th>
                <th>Built</th>
                <th>Status</th>
                <th>Action</th>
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
                  <td>{robot.owner_username ?? "—"}</td>
                  <td>{robot.ai_built ? "AI" : "Human"}</td>
                  <td>{robot.deleted_at ? "Deleted" : "Live"}</td>
                  <td>
                    {robot.deleted_at ? (
                      <span className="muted">—</span>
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
        )}
      </section>

      <section className="card">
        <h2>Championships, ladders, and tournaments</h2>
        {championships.length === 0 ? (
          <p className="muted">None yet.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Kind</th>
                <th>Visibility</th>
                <th>Status</th>
                <th>Updated</th>
                <th>Action</th>
              </tr>
            </thead>
            <tbody>
              {championships.map((championship) => (
                <tr key={championship.id}>
                  <td>{championship.name ?? "Unnamed"}</td>
                  <td>
                    {championship.kind === "tournament"
                      ? "Tournament"
                      : championship.visibility === "private"
                        ? "Private ladder"
                        : "Championship"}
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
        )}
      </section>

      <section className="card">
        <h2>Invite codes</h2>
        <AdminInviteForm />
        {invites.length === 0 ? (
          <p className="muted">No invite codes yet.</p>
        ) : (
          <table>
            <thead>
              <tr>
                <th>Status</th>
                <th>Created by</th>
                <th>Used by</th>
                <th>Created</th>
                <th>Expires</th>
                <th>Action</th>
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
                        label="Revoke invite"
                        warning="Revoke this unused invite code?"
                      />
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </section>
    </div>
  );
}
