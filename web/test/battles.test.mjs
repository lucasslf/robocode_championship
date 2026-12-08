import assert from "node:assert/strict";
import test from "node:test";

import {
  battleSplit,
  describeBattleSplit,
  formatBattleSplit,
} from "../src/lib/battles.ts";

test("split lines up with pairings, cross is the rest", () => {
  const row = {
    battles: 175,
    division_battles: 28,
    cross_division_battles: 147,
  };
  assert.deepEqual(battleSplit(row), { division: 28, crossDivision: 147 });
  assert.equal(formatBattleSplit(row), "28+147");
  assert.equal(
    describeBattleSplit(row),
    "175 battles (28 division + 147 cross-division)",
  );
});

test("no cross battles renders plain total", () => {
  const row = { battles: 110, division_battles: 110, cross_division_battles: 0 };
  assert.equal(formatBattleSplit(row), "110");
  assert.equal(describeBattleSplit(row), "110 battles");
});

test("older payload without split falls back to all-division", () => {
  assert.deepEqual(battleSplit({ battles: 3 }), {
    division: 3,
    crossDivision: 0,
  });
  assert.equal(formatBattleSplit({ battles: 1 }), "1");
  assert.equal(describeBattleSplit({ battles: 1 }), "1 battle");
});
