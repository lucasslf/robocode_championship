import Link from "next/link";

import { createTournamentAction } from "@/app/actions";
import { EntryPicker } from "@/components/EntryPicker";
import { HelpTip } from "@/components/HelpTip";
import { requireUser } from "@/lib/session";

export default async function NewTournamentPage({
  searchParams,
}: {
  searchParams: Promise<{ error?: string }>;
}) {
  const { user } = await requireUser();
  const { error } = await searchParams;

  return (
    <div className="stack">
      <p>
        <Link href="/tournaments">← Tournaments</Link>
      </p>
      <h1>New tournament</h1>
      <p className="muted">
        Run-once round-robin: pick robot versions — your own any version,
        other people&apos;s only where the owner allows it. It runs the
        chosen number of battles per pairing, then declares a winner.
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      <form className="stack" action={createTournamentAction}>
        <label>
          Name
          <input name="name" type="text" required maxLength={255} />
        </label>
        <label>
          Visibility
          <select name="visibility" defaultValue="public">
            <option value="public">Public — everyone can see it</option>
            <option value="private">Private — participants only</option>
          </select>
        </label>
        <label>
          Format
          <select name="format" defaultValue="round_robin" disabled>
            <option value="round_robin">Round-robin</option>
          </select>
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
        <EntryPicker userId={user.id} participationLabel="tournament" />
        <button className="button" type="submit">
          Create tournament
        </button>
      </form>
    </div>
  );
}
