import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";

// Pin the CSP wiring (issue #249): the policy is per-request and
// nonce-based in the proxy, so next.config.ts must not reintroduce
// a static CSP (which could only allow 'unsafe-inline' scripts).
const config = readFileSync(
  new URL("../next.config.ts", import.meta.url),
  "utf8",
);
const proxy = readFileSync(
  new URL("../src/proxy.ts", import.meta.url),
  "utf8",
);

test("next.config.ts has no static CSP or unsafe-inline", () => {
  assert.ok(!config.includes("unsafe-inline"));
  assert.ok(!config.includes('"Content-Security-Policy"'));
  // The other static security headers stay.
  assert.ok(config.includes("X-Content-Type-Options"));
  assert.ok(config.includes("X-Frame-Options"));
  assert.ok(config.includes("Referrer-Policy"));
});

test("proxy generates a nonce and forwards it for rendering", () => {
  assert.match(proxy, /crypto\.getRandomValues\(new Uint8Array\(16\)\)/);
  assert.match(proxy, /requestHeaders\.set\("x-nonce", nonce\)/);
  assert.match(
    proxy,
    /requestHeaders\.set\("Content-Security-Policy", csp\)/,
  );
  assert.match(proxy, /response\.headers\.set\("Content-Security-Policy", csp\)/);
});
