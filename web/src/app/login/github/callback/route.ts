import { cookies } from "next/headers";
import { NextResponse } from "next/server";

import { ApiError, githubExchange } from "@/lib/api";
import {
  decodeGithubOAuthState,
  OAUTH_COOKIE,
} from "@/lib/github-oauth";
import { safeNextPath } from "@/lib/next-path";
import { sessionToken, setSession } from "@/lib/session";


/**
 * GitHub OAuth callback (#270): verify the CSRF state cookie,
 * exchange the code through robot-service (which holds the
 * client secret), then set the normal session cookie.
 */
export async function GET(request: Request) {
  const url = new URL(request.url);
  const origin = url.origin;
  const store = await cookies();
  const saved = decodeGithubOAuthState(store.get(OAUTH_COOKIE)?.value);
  store.delete({ name: OAUTH_COOKIE, path: "/login/github" });
  const fail = (code: string) =>
    NextResponse.redirect(new URL(`/login?error=${code}`, origin));

  const callbackUrl = process.env.GITHUB_OAUTH_CALLBACK_URL;
  if (!callbackUrl) return fail("github-unavailable");
  if (url.searchParams.get("error")) return fail("github-failed");
  const code = url.searchParams.get("code");
  const state = url.searchParams.get("state");
  if (!saved || !code || !state || saved.state !== state) {
    return fail("github-failed");
  }
  try {
    const linkToken = saved.link
      ? ((await sessionToken()) ?? undefined)
      : undefined;
    if (saved.link && !linkToken) return fail("github-failed");
    const { token } = await githubExchange(
      code,
      callbackUrl,
      saved.inviteCode ?? undefined,
      linkToken,
    );
    await setSession(token);
    const destination = saved.link
      ? "/account?saved=github-linked"
      : (safeNextPath(saved.next) ?? "/robots");
    return NextResponse.redirect(new URL(destination, origin));
  } catch (error) {
    if (error instanceof ApiError && error.status === 403) {
      return fail("github-invite-required");
    }
    return fail("github-failed");
  }
}
