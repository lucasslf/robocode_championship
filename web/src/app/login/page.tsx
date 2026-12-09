import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { LoginForm } from "@/components/AuthForms";
import { registrationConfig } from "@/lib/api";
import { safeNextPath } from "@/lib/next-path";
import { registerLinkLabel } from "@/lib/registration";
import { errorMessageForCode } from "@/lib/error-codes";
import { getCurrentUser } from "@/lib/session";

export const metadata: Metadata = { title: "Log in" };

export default async function LoginPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string; next?: string; reset?: string }>;
}) {
  const { error, next, reset } = await searchParams;
  const nextPath = safeNextPath(next);
  if (await getCurrentUser().catch(() => null)) {
    redirect(nextPath ?? "/robots");
  }
  const { inviteRequired, githubOAuthEnabled } =
    await registrationConfig();

  return (
    <section className="card">
      <h1>Log in</h1>
      {reset ? (
        <p className="alert success" role="status">
          Password reset. Log in with your new password.
        </p>
      ) : null}
      <LoginForm initialError={errorMessageForCode(error)} nextPath={nextPath} />
      {githubOAuthEnabled ? (
        <p>
          <Link
            className="button secondary"
            href={
              nextPath
                ? `/login/github?next=${encodeURIComponent(nextPath)}`
                : "/login/github"
            }
          >
            Continue with GitHub
          </Link>
        </p>
      ) : null}
      <p>
        No account?{" "}
        <Link href="/register">{registerLinkLabel(inviteRequired)}</Link>
        {" · "}
        <Link href="/reset-password">Reset password</Link>
      </p>
    </section>
  );
}
