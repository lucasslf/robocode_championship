import type { Metadata } from "next";
import Link from "next/link";

import { createPrivateLadderAction } from "@/app/actions";
import { EntryPicker } from "@/components/EntryPicker";
import { HelpTip } from "@/components/HelpTip";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "New private ladder" };

export default async function NewLadderPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  const { user } = await requireUser();
  const { error } = await searchParams;

  return (
    <div className="stack">
      <p>
        <Link href="/ladders">← My private ladders</Link>
      </p>
      <h1>New private ladder</h1>
      <p className="muted">
        Pick robot versions — your own any version, other people&apos;s only
        where the owner allows it. The ladder runs the chosen number of
        battles per pairing, then stops. Only participants can see it.
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      <form className="stack" action={createPrivateLadderAction}>
        <label>
          Name
          <input name="name" type="text" required maxLength={255} />
        </label>
        <label>
          Battles per pairing (1–10)<HelpTip label="Battles per pairing" text="How many battles each pair of selected robot versions fights. More battles means steadier standings and a longer run." />
          <input
            name="battles_per_pairing"
            type="number"
            min={1}
            max={10}
            defaultValue={1}
            required
          />
        </label>
        <EntryPicker userId={user.id} participationLabel="private ladder" />
        <button className="button" type="submit">
          Create private ladder
        </button>
      </form>
    </div>
  );
}
