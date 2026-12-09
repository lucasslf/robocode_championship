import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { startLadderAction } from "@/app/actions";
import { AutoRefresh } from "@/components/AutoRefresh";
import { ChampionshipResultsView } from "@/components/ChampionshipResultsView";
import { SubmitButton } from "@/components/SubmitButton";
import {
  ApiError,
  getChampionshipResults,
  listRobots,
  type ChampionshipResults,
} from "@/lib/api";
import { errorMessageForCode } from "@/lib/error-codes";
import { requireUser } from "@/lib/session";

export const metadata: Metadata = { title: "Private ladder" };

export default async function LadderPage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ error?: string; started?: string }>;
}) {
  const { id } = await params;
  const { user, token } = await requireUser(`/ladders/${id}`);
  const { error, started } = await searchParams;
  const errorText = errorMessageForCode(error);
  let payload: ChampionshipResults;
  try {
    payload = await getChampionshipResults(id, token);
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) {
      notFound();
    }
    throw e;
  }
  const { championship } = payload;

  const robotNames = new Map<string, string>();
  const robotAiBuilt = new Map<string, boolean>();
  try {
    for (const robot of await listRobots()) {
      robotNames.set(robot.id, robot.name);
      robotAiBuilt.set(robot.id, robot.ai_built);
    }
  } catch {
    // Standings still render with snapshot/result names / ids.
  }

  const canStart =
    championship.status === "ready" &&
    (championship.owner_id === user.id || user.role === "admin");

  return (
    <div className="stack">
      <p>
        <Link href="/ladders">← My private ladders</Link>
      </p>
      {errorText ? <p className="alert error" role="alert">{errorText}</p> : null}
      {started ? <p className="alert success" role="status">Ladder started.</p> : null}
      {championship.status === "pending" ||
      championship.status === "started" ? (
        <>
          <AutoRefresh />
          <p className="alert" role="status">
            {championship.status === "pending"
              ? "Validating robots… this page refreshes automatically."
              : "Battles are running… this page refreshes automatically."}
          </p>
        </>
      ) : null}
      {championship.status === "failed" ? (
        <p className="alert error" role="alert">
          This ladder could not finish: at least one battle failed
          before it started and exhausted its retries. Standings
          below cover the battles that did finish.
        </p>
      ) : null}
      {canStart ? (
        <form action={startLadderAction.bind(null, id)}>
          <SubmitButton pendingLabel="Starting…">Start ladder</SubmitButton>
        </form>
      ) : null}
      <ChampionshipResultsView
        payload={payload}
        robotAiBuilt={robotAiBuilt}
        robotNames={robotNames}
      />
    </div>
  );
}
