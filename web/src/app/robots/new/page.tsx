import type { Metadata } from "next";

import { NewRobotForm } from "@/components/RobotForms";
import { errorMessageForCode } from "@/lib/error-codes";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "New robot" };

export default async function NewRobotPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  await requireUser("/robots/new");
  const { error } = await searchParams;

  return (
    <section className="card">
      <h1>New robot</h1>
      <p className="muted">
        Creating a robot requires its jar. The name is inferred from the jar
        unless you provide one.
      </p>
      <NewRobotForm initialError={errorMessageForCode(error)} />
    </section>
  );
}
