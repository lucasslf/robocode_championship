import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { RegisterForm } from "@/components/AuthForms";
import { registrationConfig } from "@/lib/api";
import { errorMessageForCode } from "@/lib/error-codes";
import { getCurrentUser } from "@/lib/session";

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
  const { inviteRequired, githubOAuthEnabled } =
    await registrationConfig();

  return (
    <section className="card">
      <h1>Register</h1>
      <p className="muted">
        {inviteRequired
          ? "Registration is invite-only while we test. To request an invite, ask the player or admin who told you about the ladders — they can issue you a code."
          : "Create an account to upload robots and enter the ladders."}
      </p>
      <RegisterForm initialError={errorMessageForCode(error)} inviteRequired={inviteRequired} />
      {githubOAuthEnabled ? (
        <form action="/login/github" method="get">
          {inviteRequired ? (
            <label>
              Invite code for GitHub signup{" "}
              <input name="invite_code" required autoComplete="off" />
            </label>
          ) : null}
          <button className="button secondary" type="submit">
            Continue with GitHub
          </button>
        </form>
      ) : null}
      <p>
        Already registered? <Link href="/login">Log in</Link>
      </p>
    </section>
  );
}
