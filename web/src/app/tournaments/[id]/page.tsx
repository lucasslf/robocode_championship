import Link from "next/link";
import { notFound } from "next/navigation";

import { startTournamentAction } from "@/app/actions";
import { ChampionshipResultsView } from "@/components/ChampionshipResultsView";
import {
  ApiError,
  getChampionshipResults,
  listRobots,
  type ChampionshipResults,
} from "@/lib/api";
import { getCurrentUser, sessionToken } from "@/lib/session";

export default async function TournamentPage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ error?: string; started?: string }>;
}) {
  const { id } = await params;
  const { error, started } = await searchParams;
  const user = await getCurrentUser().catch(() => null);
  let payload: ChampionshipResults;
  try {
    payload = await getChampionshipResults(id, await sessionToken());
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) {
      notFound();
    }
    throw e;
  }
  const { championship } = payload;
  if (championship.kind !== "tournament") {
    notFound();
  }

  const robotNames = new Map<string, string>();
  try {
    for (const robot of await listRobots()) {
      robotNames.set(robot.id, robot.name);
    }
  } catch {
    // Standings still render with snapshot/result names / ids.
  }

  const canStart =
    championship.status === "ready" &&
    user !== null &&
    (championship.owner_id === user.id || user.role === "admin");

  return (
    <div className="stack">
      <p>
        <Link href="/tournaments">← Tournaments</Link>
      </p>
      {error ? <p className="alert error">{error}</p> : null}
      {started ? <p className="alert success">Tournament started.</p> : null}
      {championship.status === "pending" ? (
        <p className="alert">
          Validating robots… refresh in a moment, then start the tournament.
        </p>
      ) : null}
      {canStart ? (
        <form action={startTournamentAction.bind(null, id)}>
          <button className="button" type="submit">
            Start tournament
          </button>
        </form>
      ) : null}
      <ChampionshipResultsView payload={payload} robotNames={robotNames} />
    </div>
  );
}
