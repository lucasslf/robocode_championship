import { redirect } from "next/navigation";

import { getCurrentUser } from "@/lib/session";

import { changePasswordAction } from "../actions";

export default async function AccountPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string; saved?: string }>;
}) {
  const user = await getCurrentUser().catch(() => null);
  if (!user) {
    redirect("/login");
  }
  const { error, saved } = await searchParams;

  return (
    <section className="card">
      <h1>Account</h1>
      <p className="muted">
        Signed in as {user.username} ({user.role}).
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      {saved ? (
        <p className="alert success">
          Password changed. Other sessions have been signed out.
        </p>
      ) : null}
      <h2>Change password</h2>
      <form action={changePasswordAction} className="stack">
        <label>
          Current password
          <input
            autoComplete="current-password"
            name="current_password"
            required
            type="password"
          />
        </label>
        <label>
          New password (at least 10 characters)
          <input
            autoComplete="new-password"
            name="new_password"
            required
            type="password"
          />
        </label>
        <button className="button" type="submit">
          Change password
        </button>
      </form>
    </section>
  );
}
