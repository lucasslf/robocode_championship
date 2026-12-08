import type { Metadata } from "next";
import Link from "next/link";

import { ResetPasswordForm } from "@/components/AuthForms";
import { errorMessageForCode } from "@/lib/error-codes";

export const metadata: Metadata = { title: "Reset password" };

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
      <ResetPasswordForm initialError={errorMessageForCode(error)} />
      <p>
        Remembered it? <Link href="/login">Log in</Link>
      </p>
    </section>
  );
}
