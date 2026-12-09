import assert from "node:assert/strict";
import test from "node:test";

import {
  decodeGithubOAuthState,
  encodeGithubOAuthState,
  githubAuthorizeUrl,
} from "./github-oauth.ts";

test("authorize URL requests no scopes", () => {
  const url = new URL(
    githubAuthorizeUrl(
      "cid",
      "https://example.test/login/github/callback",
      "state-1234567890",
    ),
  );
  assert.equal(url.origin + url.pathname, "https://github.com/login/oauth/authorize");
  assert.equal(url.searchParams.get("scope"), null);
  assert.equal(url.searchParams.get("state"), "state-1234567890");
  assert.equal(
    url.searchParams.get("redirect_uri"),
    "https://example.test/login/github/callback",
  );
});

test("state cookie round-trips and rejects junk", () => {
  const value = {
    state: "a".repeat(32),
    next: "/account",
    inviteCode: "inv_x",
    link: true,
  };
  assert.deepEqual(decodeGithubOAuthState(encodeGithubOAuthState(value)), value);
  assert.equal(decodeGithubOAuthState(undefined), null);
  assert.equal(decodeGithubOAuthState("not-base64-json"), null);
  assert.equal(
    decodeGithubOAuthState(
      Buffer.from(JSON.stringify({ state: "short" })).toString("base64url"),
    ),
    null,
  );
});
