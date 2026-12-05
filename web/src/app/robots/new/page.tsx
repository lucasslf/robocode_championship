import { NewRobotForm } from "@/components/RobotForms";
import { requireUser } from "@/lib/session";

export default async function NewRobotPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  await requireUser();
  const { error } = await searchParams;

  return (
    <section className="card">
      <h1>New robot</h1>
      <p className="muted">
        Creating a robot requires its jar. The name is inferred from the jar
        unless you provide one.
      </p>
      <NewRobotForm initialError={error} />
    </section>
  );
}
