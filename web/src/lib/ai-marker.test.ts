import assert from "node:assert/strict";
import test from "node:test";

import { shouldShowAiMarkers } from "./ai-marker.ts";

test("markers only on a mixed AI/human field", () => {
  assert.equal(shouldShowAiMarkers([true, false]), true);
  assert.equal(shouldShowAiMarkers([false, true, true]), true);
  // AI-only surface: every row would carry the same dot.
  assert.equal(shouldShowAiMarkers([true, true]), false);
  assert.equal(shouldShowAiMarkers([false, false]), false);
  assert.equal(shouldShowAiMarkers([]), false);
});

test("unknown flags count as neither side", () => {
  assert.equal(shouldShowAiMarkers([true, null, undefined]), false);
  assert.equal(shouldShowAiMarkers([false, null]), false);
  assert.equal(shouldShowAiMarkers([true, null, false]), true);
});
