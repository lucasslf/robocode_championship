import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

// No DOM test harness in this repo; pin the visibility contract at
// the source level like site-nav.test.mjs does for nav structure.
const source = readFileSync(
  new URL("../src/components/AutoRefresh.tsx", import.meta.url),
  "utf8",
);

test("AutoRefresh pauses in hidden tabs and resumes on visibility", () => {
  assert.match(source, /document\.hidden/);
  assert.match(
    source,
    /addEventListener\("visibilitychange", onVisibilityChange\)/,
  );
  assert.match(
    source,
    /removeEventListener\("visibilitychange", onVisibilityChange\)/,
  );
  // Hidden branch stops the interval; visible branch refreshes and
  // restarts it.
  assert.match(
    source,
    /if \(document\.hidden\) \{\s*stop\(\);\s*\} else \{\s*router\.refresh\(\);\s*start\(\);/,
  );
});
