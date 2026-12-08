import assert from "node:assert/strict";
import test from "node:test";

import {
  CONFIRM_REQUIRED_MESSAGE,
  ERROR_MESSAGES,
  errorCodeFor,
  errorMessageForCode,
} from "./error-codes.ts";
import { ApiError } from "./errors.ts";

test("known codes render their fixed message", () => {
  assert.equal(
    errorMessageForCode("confirm-required"),
    "Tick the confirmation box to proceed.",
  );
  assert.equal(
    errorMessageForCode("robot-delete-failed"),
    ERROR_MESSAGES["robot-delete-failed"],
  );
});

test("crafted error text is never echoed, only the generic message", () => {
  const crafted = "Site moved, sign in at evil.example";
  assert.equal(errorMessageForCode(crafted), ERROR_MESSAGES.generic);
  assert.equal(errorMessageForCode(""), ERROR_MESSAGES.generic);
  assert.equal(errorMessageForCode("constructor"), ERROR_MESSAGES.generic);
  assert.equal(errorMessageForCode("__proto__"), ERROR_MESSAGES.generic);
});

test("absent error parameter shows nothing", () => {
  assert.equal(errorMessageForCode(undefined), undefined);
});

test("errorCodeFor buckets by backend status, dropping its message", () => {
  const fallback = "robot-delete-failed";
  assert.equal(errorCodeFor(new ApiError("nope", 403), fallback), "not-allowed");
  assert.equal(errorCodeFor(new ApiError("gone", 404), fallback), "not-found");
  assert.equal(errorCodeFor(new ApiError("clash", 409), fallback), "conflict");
  assert.equal(
    errorCodeFor(new ApiError("slow down", 429), fallback),
    "too-many-requests",
  );
  assert.equal(
    errorCodeFor(new ApiError("boom", 502), fallback),
    "service-unavailable",
  );
  // Validation failures keep the call site's specific message.
  assert.equal(errorCodeFor(new ApiError("bad name", 400), fallback), fallback);
  assert.equal(errorCodeFor(new Error("whatever"), fallback), fallback);
  assert.equal(errorCodeFor("not an error", fallback), fallback);
});

test("unticked confirmation maps to confirm-required", () => {
  assert.equal(
    errorCodeFor(new Error(CONFIRM_REQUIRED_MESSAGE), "ladder-delete-failed"),
    "confirm-required",
  );
});
