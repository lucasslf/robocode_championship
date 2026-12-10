/**
 * Registration invite gate, as reported by robot-service
 * GET /auth/registration-config. The backend flag
 * (REGISTRATION_INVITE_REQUIRED, default true while testing, flipped
 * to false at public launch) is the single source of truth; the web
 * UI only mirrors it.
 *
 * Parsing fails closed: anything other than an explicit
 * `invite_required: false` keeps the invite-code field, matching the
 * backend, which rejects registration without a code in that mode.
 */
export function inviteRequiredFromConfig(data: unknown): boolean {
  if (data && typeof data === "object" && "invite_required" in data) {
    return (data as { invite_required: unknown }).invite_required !== false;
  }
  return true;
}

export function registerLinkLabel(inviteRequired: boolean): string {
  return inviteRequired ? "Register with an invite code" : "Register";
}

/** GitHub OAuth (#270): only an explicit true enables the button. */
export function githubOAuthEnabledFromConfig(data: unknown): boolean {
  return Boolean(
    data &&
      typeof data === "object" &&
      "github_oauth_enabled" in data &&
      (data as { github_oauth_enabled: unknown })
        .github_oauth_enabled === true,
  );
}
