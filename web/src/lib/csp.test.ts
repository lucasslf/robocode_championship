import assert from "node:assert/strict";
import test from "node:test";

import { buildContentSecurityPolicy } from "./csp.ts";

function directive(csp: string, name: string): string {
  const found = csp
    .split("; ")
    .find((part) => part === name || part.startsWith(`${name} `));
  assert.ok(found, `missing ${name} in ${csp}`);
  return found;
}

test("production script-src is nonce-based without unsafe-inline/eval", () => {
  const csp = buildContentSecurityPolicy("abc123");
  const scriptSrc = directive(csp, "script-src");
  assert.ok(scriptSrc.includes("'nonce-abc123'"));
  assert.ok(scriptSrc.includes("'strict-dynamic'"));
  assert.ok(!scriptSrc.includes("'unsafe-inline'"));
  assert.ok(!scriptSrc.includes("'unsafe-eval'"));
});

test("development adds unsafe-eval for HMR but still no unsafe-inline", () => {
  const scriptSrc = directive(
    buildContentSecurityPolicy("abc123", { development: true }),
    "script-src",
  );
  assert.ok(scriptSrc.includes("'unsafe-eval'"));
  assert.ok(!scriptSrc.includes("'unsafe-inline'"));
});

test("the rest of the policy stays locked down", () => {
  const csp = buildContentSecurityPolicy("abc123");
  assert.equal(directive(csp, "default-src"), "default-src 'self'");
  assert.equal(directive(csp, "object-src"), "object-src 'none'");
  assert.equal(directive(csp, "frame-ancestors"), "frame-ancestors 'none'");
  assert.equal(directive(csp, "base-uri"), "base-uri 'self'");
  assert.equal(directive(csp, "form-action"), "form-action 'self'");
  assert.equal(directive(csp, "connect-src"), "connect-src 'self'");
  // Style attributes (React style props) cannot carry a nonce.
  assert.equal(
    directive(csp, "style-src"),
    "style-src 'self' 'unsafe-inline'",
  );
});
