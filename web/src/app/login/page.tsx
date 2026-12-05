import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { getCurrentUser } from "@/lib/session";

import { loginAction } from "../actions";

export const metadata: Metadata = { title: "Log in" };

export default async function LoginPage({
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
      <h1>Log in</h1>
      {error ? <p className="alert error">{error}</p> : null}
      <form action={loginAction} className="stack">
        <label>
          Username
          <input autoComplete="username" name="username" required type="text" />
        </label>
        <label>
          Password
          <input
            autoComplete="current-password"
            name="password"
            required
            type="password"
          />
        </label>
        <button className="button" type="submit">
          Log in
        </button>
      </form>
      <p>
        No account? <Link href="/register">Register with an invite code</Link>
      </p>
    </section>
  );
}
