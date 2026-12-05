import assert from "node:assert/strict";
import test from "node:test";

import { attributionLabel } from "./attribution.ts";

test("claimed robot shows its owner", () => {
  assert.equal(
    attributionLabel({ owner_username: "lucasslf", author_name: null }),
    "lucasslf",
  );
});

test("claimed legacy robot keeps original author visible", () => {
  assert.equal(
    attributionLabel({
      owner_username: "someone",
      author_name: "Original Author",
    }),
    "someone (originally by Original Author)",
  );
});

test("unclaimed robot shows recorded author, marked unclaimed", () => {
  assert.equal(
    attributionLabel({ owner_username: null, author_name: "Legacy Author" }),
    "Legacy Author (unclaimed)",
  );
});

test("no owner and no author is a dash, never a fake name", () => {
  assert.equal(
    attributionLabel({ owner_username: null, author_name: null }),
    "—",
  );
});
