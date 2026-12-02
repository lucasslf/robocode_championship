import Link from "next/link";
import { notFound } from "next/navigation";

import { ChampionshipResultsView } from "@/components/ChampionshipResultsView";
import {
  ApiError,
  getChampionshipResults,
  listRobots,
  type ChampionshipResults,
} from "@/lib/api";
import { sessionToken } from "@/lib/session";

export default async function ChampionshipPage({
  params,
}: {
  params: Promise<{ id: string }>;
}) {
  const { id } = await params;
  let payload: ChampionshipResults;
  try {
    payload = await getChampionshipResults(id, await sessionToken());
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) {
      notFound();
    }
    throw e;
  }

  // Robot display names from robot-service; entry snapshots and battle
  // results carry names as fallback for robots since deleted.
  const robotNames = new Map<string, string>();
  try {
    for (const robot of await listRobots()) {
      robotNames.set(robot.id, robot.name);
    }
  } catch {
    // Standings still render with snapshot/result names / ids.
  }

  return (
    <div className="stack">
      <p>
        <Link href="/championships">← All championships</Link>
      </p>
      <ChampionshipResultsView payload={payload} robotNames={robotNames} />
    </div>
  );
}
