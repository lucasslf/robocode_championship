import Link from "next/link";

import { resetPasswordAction } from "../actions";

export default async function ResetPasswordPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  const { error } = await searchParams;

  return (
    <section className="card">
      <h1>Reset password</h1>
      <p className="muted">
        Enter the one-time reset token an admin gave you. It expires
        one hour after it was created.
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      <form action={resetPasswordAction} className="stack">
        <label>
          Reset token
          <input autoComplete="off" name="token" required type="text" />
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
          Reset password
        </button>
      </form>
      <p>
        Remembered it? <Link href="/login">Log in</Link>
      </p>
    </section>
  );
}
