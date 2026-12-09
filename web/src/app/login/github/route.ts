import { randomBytes } from "node:crypto";

import { cookies } from "next/headers";
import { NextResponse } from "next/server";

import {
  encodeGithubOAuthState,
  githubAuthorizeUrl,
  OAUTH_COOKIE,
} from "@/lib/github-oauth";
import { safeNextPath } from "@/lib/next-path";
import { cookieSecure } from "@/lib/session";

/**
 * Start GitHub OAuth (#270): mint the CSRF state, stash it (with
 * the post-login destination, optional invite code, and link
 * intent) in an httpOnly cookie, and redirect to GitHub.
 * Lives under /login/github because Caddy blocks /auth/* from
 * the public origin.
 */
export async function GET(request: Request) {
  const clientId = process.env.GITHUB_OAUTH_CLIENT_ID;
  const callbackUrl = process.env.GITHUB_OAUTH_CALLBACK_URL;
  const origin = new URL(request.url).origin;
  if (!clientId || !callbackUrl) {
    return NextResponse.redirect(
      new URL("/login?error=github-unavailable", origin),
    );
  }
  const params = new URL(request.url).searchParams;
  const state = randomBytes(32).toString("base64url");
  const inviteCode = params.get("invite_code")?.trim() || null;
  const store = await cookies();
  store.set(
    OAUTH_COOKIE,
    encodeGithubOAuthState({
      state,
      next: safeNextPath(params.get("next")),
      inviteCode: inviteCode && inviteCode.length <= 128 ? inviteCode : null,
      link: params.get("link") === "1",
    }),
    {
      httpOnly: true,
      sameSite: "lax",
      secure: cookieSecure(),
      path: "/login/github",
      maxAge: 600,
    },
  );
  return NextResponse.redirect(
    githubAuthorizeUrl(clientId, callbackUrl, state),
  );
}

