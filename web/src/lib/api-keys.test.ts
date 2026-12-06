import assert from "node:assert/strict";
import test from "node:test";

import { parseApiKeyScopes } from "./api-keys.ts";

test("parseApiKeyScopes keeps known scopes in canonical order", () => {
  assert.deepEqual(
    parseApiKeyScopes(["battles:write", "robots:read", "robots:read", "admin", 42, null]),
    ["robots:read", "battles:write"],
  );
  assert.deepEqual(parseApiKeyScopes([]), []);
});
