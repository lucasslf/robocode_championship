import type { ReplayCaptureEvent, ReplayTimelineEvent } from "./api";

/**
 * Paint is per-turn in the original engine: not drawn this turn =
 * not shown (issue #160, F4). Capture events are stamped with the
 * post-increment clock, so the paint for frame turn N carries
 * turn N+1; the round-start batch is stamped 0 and is shown with
 * the first frame. All paint events for that turn merge (a robot
 * can paint in several dispatch batches in one turn).
 */
export function paintEventsForFrame(
  events: ReplayCaptureEvent[] | undefined,
  frameTurn: number,
  hiddenRobots: ReadonlySet<string> = new Set(),
): ReplayCaptureEvent[] {
  if (!events) return [];
  return events.filter(
    (event) =>
      event.type === "paint" &&
      !hiddenRobots.has(event.robot) &&
      (event.turn === frameTurn + 1 ||
        (frameTurn === 0 && event.turn === 0)),
  );
}

/** Timeline turn, normalizing round_ended's `turns` field (F8). */
export function timelineEventTurn(event: ReplayTimelineEvent): number {
  if (typeof event.turn === "number") return event.turn;
  const turns = event.turns;
  return typeof turns === "number" ? turns : 0;
}

const EVENT_TYPE_LABELS: Record<string, string> = {
  shot: "Shots",
  bullet_hit: "Bullet hits",
  bullet_hit_bullet: "Bullet collisions",
  bullet_missed: "Bullet misses",
  robot_hit: "Robot collisions",
  wall_hit: "Wall hits",
  death: "Deaths",
  skipped_turn: "Skipped turns",
  robot_error: "Robot errors",
  round_ended: "Round ended",
  match_killed: "Match killed",
};

export function humanizeEventType(type: string): string {
  return (
    EVENT_TYPE_LABELS[type] ??
    type.replace(/_/g, " ").replace(/^./, (c) => c.toUpperCase())
  );
}
