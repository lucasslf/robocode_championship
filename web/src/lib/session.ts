import { cache } from "react";

import { cookies } from "next/headers";
import { redirect } from "next/navigation";

import { ApiError, currentUser, type User } from "./api";
import type { ErrorCode } from "./error-codes";
import { safeNextPath } from "./next-path";

const COOKIE_NAME = "robocode_session";
const DEFAULT_MAX_AGE_SECONDS = 24 * 60 * 60;

function tokenMaxAge(token: string): number {
  try {
    const payload = token.split(".")[1];
    if (!payload) return DEFAULT_MAX_AGE_SECONDS;
    const decoded = JSON.parse(
      Buffer.from(payload, "base64url").toString("utf8"),
    ) as { exp?: unknown };
    if (typeof decoded.exp === "number") {
      const remaining = decoded.exp - Math.floor(Date.now() / 1000);
      if (remaining > 0) return remaining;
    }
  } catch {
    // Fall through to the backend's default token lifetime.
  }
  return DEFAULT_MAX_AGE_SECONDS;
}

export function cookieSecure(): boolean {
  const override = process.env.SESSION_COOKIE_SECURE;
  if (override !== undefined) {
    return override.toLowerCase() === "true";
  }
  return process.env.NODE_ENV === "production";
}

export async function sessionToken(): Promise<string | null> {
  const store = await cookies();
  return store.get(COOKIE_NAME)?.value ?? null;
}

export async function setSession(token: string): Promise<void> {
  const store = await cookies();
  store.set(COOKIE_NAME, token, {
    httpOnly: true,
    sameSite: "lax",
    secure: cookieSecure(),
    path: "/",
    maxAge: tokenMaxAge(token),
  });
}

export async function clearSession(): Promise<void> {
  const store = await cookies();
  store.delete(COOKIE_NAME);
}

// Memoized per request (#163): layout + page each called this,
// doubling /auth/me round trips per render.
export const getCurrentUser = cache(
  async (): Promise<User | null> => {
    const token = await sessionToken();
    if (!token) return null;
    try {
      return await currentUser(token);
    } catch (error) {
      if (
        error instanceof ApiError &&
        (error.status === 401 || error.status === 403)
      ) {
        return null;
      }
      throw error;
    }
  },
);

export async function requireUser(
  nextPath?: string,
): Promise<{ user: User; token: string }> {
  const token = await sessionToken();
  const user = token ? await getCurrentUser() : null;
  if (!token || !user) {
    // Preserve the destination through login (UX 5): a shared
    // deep link or an expired session lands back where it aimed.
    const next = safeNextPath(nextPath);
    redirect(next ? `/login?next=${encodeURIComponent(next)}` : "/login");
  }
  return { user, token };
}

export async function requireAdmin(): Promise<{
  user: User;
  token: string;
}> {
  const session = await requireUser();
  if (session.user.role !== "admin") {
    redirect("/");
  }
  return session;
}

export function errorMessage(error: unknown): string {
  if (error instanceof Error && error.message) return error.message;
  return "Something went wrong. Try again.";
}

/**
 * Redirect target carrying an error *code* (issue #250): pages map
 * it to a fixed message via errorMessageForCode, so no free text —
 * backend or attacker-crafted — is ever rendered from the URL.
 */
export function withError(path: string, code: ErrorCode): string {
  return `${path}?error=${code}`;
}
