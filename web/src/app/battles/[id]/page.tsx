import type { Metadata } from "next";
import Link from "next/link";
import { notFound } from "next/navigation";

import { BattleVisualizer } from "@/components/BattleVisualizer";
import {
  ApiError,
  getBattleReplay,
  getBattleResult,
  type BattleReplay,
  type BattleResult,
} from "@/lib/api";
import { sessionToken } from "@/lib/session";

export const metadata: Metadata = { title: "Battle replay" };

export default async function BattlePage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{ round?: string; speed?: string; paused?: string }>;
}) {
  const { id } = await params;
  const query = await searchParams;
  const round = Math.max(1, Number(query.round ?? "1") || 1);
  const speed = [0.5, 1, 2, 4].includes(Number(query.speed))
    ? Number(query.speed)
    : 1;
  const initialPlaying =
    query.paused === "1" ? false : query.paused === "0" ? true : null;

  // Authorize through championship-service first: private-ladder
  // battles are 404 for non-participants, exactly like results.
  let battle: BattleResult;
  try {
    battle = await getBattleResult(id, await sessionToken());
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) notFound();
    throw e;
  }

  let replay: BattleReplay | null = null;
  try {
    replay = await getBattleReplay(id, round, battle.capture_access);
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 404)) throw e;
  }

  const name1 = battle.robot_1_name ?? battle.robot_1.slice(0, 8);
  const name2 = battle.robot_2_name ?? battle.robot_2.slice(0, 8);
  return (
    <div className="stack">
      <p>
        <Link href="/">← Public ladders</Link>
      </p>
      <section className="card stack">
        <h1>
          {name1} vs {name2}
        </h1>
        <p className="muted">
          {battle.score_1 ?? "—"} – {battle.score_2 ?? "—"} ·{" "}
          {battle.status.replace(/_/g, " ")}
        </p>
        {replay ? (
          <>
            <BattleVisualizer
              replay={replay}
              battleId={id}
              initialSpeed={speed}
              initialPlaying={initialPlaying}
            />
          </>
        ) : (
          <p className="muted">
            No recording for this battle — recordings are kept for a
            limited time, then pruned. The result above stays.
          </p>
        )}
      </section>
    </div>
  );
}
