import assert from "node:assert/strict";
import test from "node:test";

import type { ReplayCaptureEvent } from "./api.ts";
import {
  humanizeEventType,
  paintEventsForFrame,
  timelineEventTurn,
} from "./replay-utils.ts";

const paint = (turn: number, robot = "A"): ReplayCaptureEvent => ({
  type: "paint",
  round: 1,
  turn,
  robot,
  ops: [],
});

test("paint is per-turn, merged within the turn, not latest-ever", () => {
  const events = [paint(0), paint(1), paint(1), paint(3), paint(3, "B")];
  // First frame: round-start batch plus turn-1 paint.
  assert.equal(paintEventsForFrame(events, 0).length, 3);
  // Frame turn 2 shows only turn-3 paint; turn 1's overlay is gone.
  assert.deepEqual(
    paintEventsForFrame(events, 2).map((e) => e.robot),
    ["A", "B"],
  );
  // A turn with no paint shows nothing (no stale overlay).
  assert.equal(paintEventsForFrame(events, 5).length, 0);
  // Per-robot toggle hides that robot's paint.
  assert.deepEqual(
    paintEventsForFrame(events, 2, new Set(["B"])).map((e) => e.robot),
    ["A"],
  );
});

test("round_ended turn falls back to turns", () => {
  assert.equal(
    timelineEventTurn({ type: "round_ended", round: 1, turns: 42 }),
    42,
  );
  assert.equal(timelineEventTurn({ type: "shot", round: 1, turn: 7 }), 7);
  assert.equal(timelineEventTurn({ type: "shot", round: 1 }), 0);
});

test("event types are humanized", () => {
  assert.equal(humanizeEventType("bullet_hit"), "Bullet hits");
  assert.equal(humanizeEventType("skipped_turn"), "Skipped turns");
  assert.equal(humanizeEventType("something_new"), "Something new");
});
