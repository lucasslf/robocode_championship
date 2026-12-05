import assert from "node:assert/strict";
import test from "node:test";

import { formatUtc } from "./format-time.ts";

test("renders UTC timestamps with an explicit UTC label", () => {
  assert.equal(
    formatUtc("2026-12-05T17:55:22Z"),
    "2026-12-05 17:55 UTC",
  );
});

test("converts offset timestamps to UTC instead of slicing them", () => {
  assert.equal(
    formatUtc("2026-12-05T12:55:22-05:00"),
    "2026-12-05 17:55 UTC",
  );
});

test("null, empty, and unparseable input stay null", () => {
  assert.equal(formatUtc(null), null);
  assert.equal(formatUtc(undefined), null);
  assert.equal(formatUtc(""), null);
  assert.equal(formatUtc("not a date"), null);
});
