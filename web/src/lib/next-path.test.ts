import assert from "node:assert/strict";
import test from "node:test";

import { safeNextPath } from "./next-path.ts";

test("same-site paths are honored", () => {
  assert.equal(safeNextPath("/ladders/abc"), "/ladders/abc");
  assert.equal(safeNextPath("/robots?uploaded=1"), "/robots?uploaded=1");
  assert.equal(safeNextPath(" /account "), "/account");
});

test("external and auth-loop paths are rejected", () => {
  assert.equal(safeNextPath("https://evil.example/"), null);
  assert.equal(safeNextPath("//evil.example/"), null);
  assert.equal(safeNextPath("/\\evil.example"), null);
  assert.equal(safeNextPath("/login"), null);
  assert.equal(safeNextPath("/login?next=/robots"), null);
  assert.equal(safeNextPath(""), null);
  assert.equal(safeNextPath(undefined), null);
  assert.equal(safeNextPath("/robots\n"), "/robots");
});
