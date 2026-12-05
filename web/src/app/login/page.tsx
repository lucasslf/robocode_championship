import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { LoginForm } from "@/components/AuthForms";
import { registrationInviteRequired } from "@/lib/api";
import { registerLinkLabel } from "@/lib/registration";
import { getCurrentUser } from "@/lib/session";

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
  const inviteRequired = await registrationInviteRequired();

  return (
    <section className="card">
      <h1>Log in</h1>
      <LoginForm initialError={error} />
      <p>
        No account?{" "}
        <Link href="/register">{registerLinkLabel(inviteRequired)}</Link>
        {" · "}
        <Link href="/reset-password">Reset password</Link>
      </p>
    </section>
  );
}
