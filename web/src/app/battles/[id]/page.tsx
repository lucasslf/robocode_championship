import type { Metadata } from "next";
import Link from "next/link";
import { notFound, redirect } from "next/navigation";

import { AiBuiltMarker } from "@/components/AiBuiltMarker";
import { BattleVisualizer } from "@/components/BattleVisualizer";
import { shouldShowAiMarkers } from "@/lib/ai-marker";
import {
  ApiError,
  getBattleReplay,
  getBattleResult,
  type BattleReplay,
  type BattleResult,
} from "@/lib/api";
import { formatUtc } from "@/lib/format-time";
import { sessionToken } from "@/lib/session";

export const metadata: Metadata = { title: "Battle replay" };

export default async function BattlePage({
  params,
  searchParams,
}: {
  params: Promise<{ id: string }>;
  searchParams: Promise<{
    round?: string;
    speed?: string;
    paused?: string;
    detail?: string;
  }>;
}) {
  const { id } = await params;
  const query = await searchParams;
  // Clamp junk rounds instead of forwarding them to a 400 (F11).
  const parsedRound = Number(query.round ?? "1");
  const round =
    Number.isInteger(parsedRound) && parsedRound >= 1
      ? Math.min(parsedRound, 200)
      : 1;
  const stride = query.detail === "full" ? 1 : 2;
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
    replay = await getBattleReplay(id, round, battle.capture_access, stride);
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 404)) throw e;
    if (round > 1) {
      // Round beyond the recording (e.g. a match-killed battle):
      // fall back to round 1 rather than claiming no recording.
      redirect(`/battles/${id}?round=1`);
    }
  }

  const name1 = battle.robot_1_name ?? battle.robot_1.slice(0, 8);
  const name2 = battle.robot_2_name ?? battle.robot_2.slice(0, 8);
  // Tag the AI-built side of a mixed battle; AI-vs-AI needs no
  // per-name marker.
  const showAiMarkers = shouldShowAiMarkers([
    battle.robot_1_ai_built,
    battle.robot_2_ai_built,
  ]);
  const forfeit1 = battle.result_1?.forfeit;
  const forfeit2 = battle.result_2?.forfeit;
  const forfeitReason = (
    battle.result_1?.forfeit_reason ?? battle.result_2?.forfeit_reason
  )?.replace(/_/g, " ");
  const forfeitNote =
    forfeit1 && forfeit2
      ? `double forfeit${forfeitReason ? `: ${forfeitReason}` : ""}`
      : forfeit1 || forfeit2
        ? `${forfeit1 ? name1 : name2} forfeited${forfeitReason ? `: ${forfeitReason}` : ""}`
        : null;
  return (
    <div className="stack">
      <p>
        <Link href="/">← Public ladders</Link>
      </p>
      <section className="card stack">
        <h1>
          {name1}
          <AiBuiltMarker
            aiBuilt={battle.robot_1_ai_built}
            show={showAiMarkers}
          />{" "}
          vs {name2}
          <AiBuiltMarker
            aiBuilt={battle.robot_2_ai_built}
            show={showAiMarkers}
          />
        </h1>
        <p className="muted">
          {battle.score_1 ?? "—"} – {battle.score_2 ?? "—"} ·{" "}
          {battle.status.replace(/_/g, " ")}
          {forfeitNote ? ` · ${forfeitNote}` : ""}
          {formatUtc(battle.finished_at)
            ? ` · finished ${formatUtc(battle.finished_at)}`
            : ""}
        </p>
        {replay ? (
          <>
            <BattleVisualizer
              // Remount per round/stride: frame, playing and filter
              // state are per-replay, and carrying a frame index
              // into a shorter round left a blank canvas. Speed /
              // paused travel in the URL and re-apply on mount.
              key={`${id}:${round}:${stride}`}
              replay={replay}
              battleId={id}
              initialSpeed={speed}
              initialPlaying={initialPlaying}
            />
          </>
        ) : (
          <p className="muted">
            {forfeitNote
              ? "No recording for this battle — it ended by forfeit, so there is no fight to replay. The result above stays."
              : "No recording for this battle — recordings are kept for a limited time, then pruned. The result above stays."}
          </p>
        )}
      </section>
    </div>
  );
}
