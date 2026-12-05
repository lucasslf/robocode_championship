import assert from "node:assert/strict";
import test from "node:test";

import type { PublicLadderStanding } from "./api.ts";
import { matchesStanding } from "./standings-filter.ts";

const row = {
  robot_name: "Wiggins",
  version_label: "0.6",
  owner_username: "lucasslf",
  owner_id: "user-1",
  division: "main",
} as PublicLadderStanding;

test("matches robot, version, and owner terms", () => {
  assert.equal(matchesStanding(row, "wig 0.6", null, false), true);
  assert.equal(matchesStanding(row, "lucasslf main", null, false), true);
  assert.equal(matchesStanding(row, "hadur", null, false), false);
});

test("mine-only requires ownership", () => {
  assert.equal(matchesStanding(row, "", "user-1", true), true);
  assert.equal(matchesStanding(row, "", "user-2", true), false);
  assert.equal(matchesStanding(row, "", null, true), false);
});
