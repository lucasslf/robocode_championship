/**
 * GitHub OAuth browser flow helpers (#270). Pure functions so the
 * state-cookie and authorize-URL shapes are unit-testable.
 *
 * No OAuth scopes are requested: omitting `scope` gives a token
 * that can only read the public profile, which is all the
 * backend needs (numeric id + login).
 */
export type GithubOAuthState = {
  state: string;
  next: string | null;
  inviteCode: string | null;
  link: boolean;
};

export function githubAuthorizeUrl(
  clientId: string,
  callbackUrl: string,
  state: string,
): string {
  const params = new URLSearchParams({
    client_id: clientId,
    redirect_uri: callbackUrl,
    state,
    allow_signup: "true",
  });
  return `https://github.com/login/oauth/authorize?${params}`;
}

export function encodeGithubOAuthState(value: GithubOAuthState): string {
  return Buffer.from(JSON.stringify(value), "utf8").toString("base64url");
}

export function decodeGithubOAuthState(
  raw: string | undefined,
): GithubOAuthState | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(
      Buffer.from(raw, "base64url").toString("utf8"),
    ) as Partial<GithubOAuthState>;
    if (typeof parsed.state !== "string" || parsed.state.length < 16) {
      return null;
    }
    return {
      state: parsed.state,
      next: typeof parsed.next === "string" ? parsed.next : null,
      inviteCode:
        typeof parsed.inviteCode === "string" ? parsed.inviteCode : null,
      link: parsed.link === true,
    };
  } catch {
    return null;
  }
}

export const OAUTH_COOKIE = "robocode_github_oauth";
