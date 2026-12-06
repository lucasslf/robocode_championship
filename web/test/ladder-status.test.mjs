import assert from "node:assert/strict";
import test from "node:test";

import {
  describeStatus,
  robotLadderStatuses,
} from "../src/lib/ladder-status.ts";

const row = (robot_id, rank, extra = {}) => ({
  rank, robot_id, robot_name: robot_id, owner_id: null,
  owner_username: null, ai_built: false, version_id: null,
  version_label: null, division: "access", aps: 50, rank_score: 50, pairings: 0,
  pairings_possible: 0,
  battles: 0, total_score: 0, provisional: true, ...extra,
});
const data = {
  config: {}, last_promotion_at: null, last_schedule_at: null,
  ladders: [
    { ladder: "human", name: "Human", divisions: {
      main: [row("other", 1)],
      access: [row("mine", 2, { aps: 61.234, rank_score: 55.678, battles: 3, pairings: 1, pairings_possible: 1 }),
               row("rival", 1)] } },
    { ladder: "mega", name: "Mega", divisions: {
      main: [], access: [row("mine", 1)] } },
  ],
};

test("finds robot across ladders with coverage", () => {
  const statuses = robotLadderStatuses(data, "mine");
  assert.equal(statuses.length, 2);
  assert.equal(statuses[0].division, "access");
  assert.equal(statuses[0].opponentsFaced, 1);
  assert.equal(statuses[0].opponentsTotal, 1);
  assert.match(describeStatus(statuses[0]), /Human: access division, #2 of 2 · rank score 55\.68 \(coverage-adjusted\) · APS 61\.23 · 3 battles, faced 1\/1 opponents · provisional/);
});

test("zero battles explains automatic scheduling", () => {
  const [status] = robotLadderStatuses(data, "mine").slice(1);
  assert.match(describeStatus(status), /no battles yet/);
});

test("no rank score yet is unranked, not numbered", () => {
  const unranked = {
    ...data,
    ladders: [{ ladder: "human", name: "Human", divisions: {
      main: [], access: [row("mine", 3, { aps: null, rank_score: null })] } }],
  };
  const [status] = robotLadderStatuses(unranked, "mine");
  assert.match(describeStatus(status), /unranked · rank score — · APS —/);
  assert.doesNotMatch(describeStatus(status), /#3/);
});

test("all 0-0 battles read as no scored battles, not no battles", () => {
  const noScore = {
    ...data,
    ladders: [{ ladder: "mega", name: "Mega", divisions: {
      main: [], access: [row("mine", 13, {
        aps: null, rank_score: null, battles: 11, pairings: 11,
        pairings_possible: 12, scored_pairings: 0,
        no_score_battles: 11 })] } }],
  };
  const [status] = robotLadderStatuses(noScore, "mine");
  assert.match(describeStatus(status),
    /unranked · rank score — · APS — · 11 battles, faced 11\/12 opponents · provisional · no scored battles yet \(11 finished 0-0, e\.g\. double forfeit\)/);
  assert.doesNotMatch(describeStatus(status), /no battles yet/);
});

test("unknown robot has no statuses", () => {
  assert.deepEqual(robotLadderStatuses(data, "nope"), []);
});
