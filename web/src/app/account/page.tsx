import type { Metadata } from "next";
import { redirect } from "next/navigation";

import { ChangePasswordForm } from "@/components/AuthForms";
import { getCurrentUser } from "@/lib/session";

export const metadata: Metadata = { title: "Account" };

export default async function AccountPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string; saved?: string }>;
}) {
  const user = await getCurrentUser().catch(() => null);
  if (!user) {
    redirect("/login?next=%2Faccount");
  }
  const { error, saved } = await searchParams;

  return (
    <section className="card">
      <h1>Account</h1>
      <p className="muted">
        Signed in as {user.username} ({user.role}).
      </p>
      {saved ? (
        <p className="alert success" role="status">
          Password changed. Other sessions have been signed out.
        </p>
      ) : null}
      <h2>Change password</h2>
      <ChangePasswordForm initialError={error} />
    </section>
  );
}
