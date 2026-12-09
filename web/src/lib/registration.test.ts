import assert from "node:assert/strict";
import test from "node:test";

import {
  githubOAuthEnabledFromConfig,
  inviteRequiredFromConfig,
  registerLinkLabel,
} from "./registration.ts";

test("explicit false opens registration", () => {
  assert.equal(inviteRequiredFromConfig({ invite_required: false }), false);
  assert.equal(registerLinkLabel(false), "Register");
});

test("true, missing, or malformed config fails closed", () => {
  assert.equal(inviteRequiredFromConfig({ invite_required: true }), true);
  assert.equal(inviteRequiredFromConfig({}), true);
  assert.equal(inviteRequiredFromConfig(null), true);
  assert.equal(inviteRequiredFromConfig("false"), true);
  assert.equal(inviteRequiredFromConfig({ invite_required: "false" }), true);
  assert.equal(
    registerLinkLabel(true),
    "Register with an invite code",
  );
});

test("github oauth only on explicit true", () => {
  assert.equal(githubOAuthEnabledFromConfig({ github_oauth_enabled: true }), true);
  assert.equal(githubOAuthEnabledFromConfig({ github_oauth_enabled: "true" }), false);
  assert.equal(githubOAuthEnabledFromConfig({}), false);
  assert.equal(githubOAuthEnabledFromConfig(null), false);
});
