import type { Metadata } from "next";
import Link from "next/link";
import { redirect } from "next/navigation";

import { RegisterForm } from "@/components/AuthForms";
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

  return (
    <section className="card">
      <h1>Register</h1>
      <p className="muted">
        Registration is invite-only while we test. To request an invite,
        ask the player or admin who told you about the ladders — they can
        issue you a code.
      </p>
      <RegisterForm initialError={error} />
      <p>
        Already registered? <Link href="/login">Log in</Link>
      </p>
    </section>
  );
}
