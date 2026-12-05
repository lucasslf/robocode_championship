import assert from "node:assert/strict";
import test from "node:test";

import { donationsUrlFromEnv } from "./donations.ts";

test("unset or blank DONATIONS_URL hides donations", () => {
  assert.equal(donationsUrlFromEnv(undefined), null);
  assert.equal(donationsUrlFromEnv(""), null);
  assert.equal(donationsUrlFromEnv("   "), null);
});

test("a valid https donation URL is accepted and normalized", () => {
  assert.equal(
    donationsUrlFromEnv("https://example.org/donate"),
    "https://example.org/donate",
  );
  assert.equal(
    donationsUrlFromEnv("  https://example.org/donate?src=ladder  "),
    "https://example.org/donate?src=ladder",
  );
});

test("non-https, relative, or malformed values fail closed", () => {
  assert.equal(donationsUrlFromEnv("http://example.org/donate"), null);
  assert.equal(donationsUrlFromEnv("//example.org/donate"), null);
  assert.equal(donationsUrlFromEnv("/donate"), null);
  assert.equal(donationsUrlFromEnv("example.org/donate"), null);
  assert.equal(donationsUrlFromEnv("javascript:alert(1)"), null);
  assert.equal(donationsUrlFromEnv("data:text/html,hi"), null);
  assert.equal(donationsUrlFromEnv("not a url"), null);
});

test("URLs with embedded credentials are rejected", () => {
  assert.equal(
    donationsUrlFromEnv("https://user:pass@example.org/donate"),
    null,
  );
  assert.equal(donationsUrlFromEnv("https://user@example.org/"), null);
});
