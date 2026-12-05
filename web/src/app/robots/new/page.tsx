import type { Metadata } from "next";
import { HelpTip } from "@/components/HelpTip";
import { requireUser } from "@/lib/session";

import { createRobotAction } from "../../actions";

export const metadata: Metadata = { title: "New robot" };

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
          Robot jar<HelpTip label="Robot jar" text="A self-contained jar with the robot class and its properties file. Name and version are inferred from it." />
          <input accept=".jar" name="file" required type="file" />
        </label>
        <label>
          Name (optional)
          <input maxLength={64} name="name" type="text" />
        </label>
        <fieldset>
          <legend>Was AI used to build this robot?<HelpTip label="AI-built declaration" text="This decides the human or AI ladder. Every robot also enters mega. Only an admin can correct it later." /></legend>
          <label className="checkbox">
            <input name="ai_built" required type="radio" value="false" />
            No — human-built
          </label>
          <label className="checkbox">
            <input name="ai_built" required type="radio" value="true" />
            Yes — AI-built
          </label>
          <p className="alert">
            This choice is permanent for you: it decides whether the robot
            competes on the human or the AI ladder (every robot also
            enters mega), and only an admin can correct it later.
          </p>
        </fieldset>
        <label className="checkbox">
          <input defaultChecked name="ladder_participation" type="checkbox" />
          Participate in the public ladder system<HelpTip label="Public ladder participation" text="The active version starts in access and can qualify for main. Turn off for a private-only robot." />
        </label>
        <label className="checkbox">
          <input defaultChecked name="private_ladder_allowed" type="checkbox" />
          Allow other players to include it in private ladders<HelpTip label="Private ladder permission" text="Other players can snapshot this robot into private ladders." />
        </label>
        <p className="muted">
          After upload, a ladder robot starts in the access division with
          a provisional ranking; battles are scheduled automatically and
          its division, rank and battle progress show on its page.
        </p>
        <button className="button" type="submit">
          Create robot
        </button>
      </form>
    </section>
  );
}
