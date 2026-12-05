import assert from "node:assert/strict";
import test from "node:test";
import { ApiError } from "../src/lib/errors.ts";

test("ApiError carries status and message", () => {
  const error = new ApiError("nope", 404);
  assert.equal(error.message, "nope");
  assert.equal(error.status, 404);
  assert.equal(error.name, "ApiError");
  assert.ok(error instanceof Error);
});
