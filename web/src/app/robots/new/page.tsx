import { requireUser } from "@/lib/session";

import { createRobotAction } from "../../actions";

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
      {error ? <p className="alert error">{error}</p> : null}
      <form action={createRobotAction} className="stack">
        <label>
          Robot jar
          <input accept=".jar" name="file" required type="file" />
        </label>
        <label>
          Name (optional)
          <input maxLength={64} name="name" type="text" />
        </label>
        <fieldset>
          <legend>Was AI used to build this robot?</legend>
          <label className="checkbox">
            <input name="ai_built" required type="radio" value="false" />
            No — human-built
          </label>
          <label className="checkbox">
            <input name="ai_built" required type="radio" value="true" />
            Yes — AI-built
          </label>
        </fieldset>
        <label className="checkbox">
          <input defaultChecked name="ladder_participation" type="checkbox" />
          Participate in the public ladder system
        </label>
        <label className="checkbox">
          <input defaultChecked name="private_ladder_allowed" type="checkbox" />
          Allow other players to include it in private ladders
        </label>
        <button className="button" type="submit">
          Create robot
        </button>
      </form>
    </section>
  );
}
