import assert from "node:assert/strict";
import test from "node:test";

import {
  supportContactFromConfig,
  supportContactHref,
} from "./contact.ts";

test("unset contact stays an unpublished placeholder", () => {
  assert.equal(supportContactFromConfig({ support_contact: null }), null);
  assert.equal(supportContactFromConfig({}), null);
  assert.equal(supportContactFromConfig(null), null);
  assert.equal(supportContactFromConfig({ support_contact: "  " }), null);
});

test("email and https contacts publish with safe hrefs", () => {
  assert.equal(
    supportContactFromConfig({ support_contact: "ops@example.org" }),
    "ops@example.org",
  );
  assert.equal(
    supportContactHref("ops@example.org"),
    "mailto:ops@example.org",
  );
  assert.equal(
    supportContactFromConfig({
      support_contact: "https://example.org/contact",
    }),
    "https://example.org/contact",
  );
  assert.equal(
    supportContactHref("https://example.org/contact"),
    "https://example.org/contact",
  );
});

test("malformed or unsafe contacts fail closed", () => {
  for (const value of [
    "not a contact",
    "javascript:alert(1)",
    "http://example.org",
    42,
    "x".repeat(201),
  ]) {
    assert.equal(
      supportContactFromConfig({ support_contact: value }),
      null,
      String(value),
    );
  }
});
