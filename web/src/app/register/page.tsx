import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { getCurrentUser } from "@/lib/session";

import { registerAction } from "../actions";

export const metadata: Metadata = { title: "Register" };

export default async function RegisterPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  if (await getCurrentUser().catch(() => null)) {
    redirect("/robots");
  }
  const { error } = await searchParams;

  return (
    <section className="card">
      <h1>Register</h1>
      <p className="muted">Registration is invite-only while we test.</p>
      {error ? <p className="alert error">{error}</p> : null}
      <form action={registerAction} className="stack">
        <label>
          Username
          <input autoComplete="username" name="username" required type="text" />
        </label>
        <label>
          Password (at least 10 characters)
          <input
            autoComplete="new-password"
            minLength={10}
            name="password"
            required
            type="password"
          />
        </label>
        <label>
          Invite code
          <input autoComplete="off" name="invite_code" required type="text" />
        </label>
        <button className="button" type="submit">
          Create account
        </button>
      </form>
      <p>
        Already registered? <Link href="/login">Log in</Link>
      </p>
    </section>
  );
}
