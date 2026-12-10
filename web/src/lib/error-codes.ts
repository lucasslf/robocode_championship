// .ts extension so node --test can resolve it (see ladder-status.ts).
import { ApiError } from "./errors.ts";

/**
 * Fixed messages for the `?error=` query parameter (issue #250).
 *
 * Redirects carry a short code, never free text, and pages render
 * only the fixed message for that code. A crafted link therefore
 * cannot put attacker-chosen text ("Site moved, sign in at …") on
 * the login/reset/account pages: an unknown code renders the
 * generic message, and the raw query value is never echoed.
 */
export const ERROR_MESSAGES = {
  generic: "Something went wrong. Try again.",
  "confirm-required": "Tick the confirmation box to proceed.",
  "not-allowed": "You do not have permission to do that.",
  "not-found": "That item no longer exists. Reload the page.",
  conflict:
    "That conflicts with the current state. Reload the page and try again.",
  "too-many-requests": "Too many requests. Wait a moment and try again.",
  "service-unavailable":
    "The service is unavailable right now. Try again in a moment.",
  "robot-delete-failed": "Could not delete that robot. Try again.",
  "version-activate-failed": "Could not activate that version. Try again.",
  "ladder-start-failed": "Could not start that ladder. Try again.",
  "user-deactivate-failed": "Could not deactivate that user. Try again.",
  "user-reactivate-failed": "Could not reactivate that user. Try again.",
  "admin-robot-delete-failed": "Could not delete that robot. Try again.",
  "admin-robot-purge-failed":
    "Could not purge that robot. Check it is soft-deleted first and that the confirmation name and reason are right, then try again.",
  "ladder-delete-failed": "Could not delete that ladder. Try again.",
  "invite-revoke-failed": "Could not revoke that invite. Try again.",
  "api-key-revoke-failed": "Could not revoke that API key. Try again.",
  "github-failed": "GitHub sign-in failed. Try again.",
  "github-unavailable": "GitHub sign-in is not available right now.",
  "github-invite-required":
    "New accounts are invite-only while we test. Register with an invite code, or add your code on the register page and try GitHub again.",
} as const;

export type ErrorCode = keyof typeof ERROR_MESSAGES;

/** Thrown by server actions when a confirm checkbox was not ticked;
 * classified back to `confirm-required` by {@link errorCodeFor}. */
export const CONFIRM_REQUIRED_MESSAGE = ERROR_MESSAGES["confirm-required"];

/**
 * Message to render for an `?error=` value: the fixed message for a
 * known code, the generic message for anything else, and undefined
 * when the parameter is absent (no error to show).
 */
export function errorMessageForCode(
  code: string | undefined,
): string | undefined {
  if (code === undefined) return undefined;
  // hasOwn, not `in`/indexing: "constructor" or "__proto__" in a
  // crafted link must fall through to the generic message.
  return Object.hasOwn(ERROR_MESSAGES, code)
    ? ERROR_MESSAGES[code as ErrorCode]
    : ERROR_MESSAGES.generic;
}

/**
 * Classify a caught error into a code for the redirect URL. The
 * backend's message text is deliberately dropped; only its status
 * (for the generic buckets) and the call site's fallback code (for
 * everything else, including 400/422 validation failures) survive.
 */
export function errorCodeFor(error: unknown, fallback: ErrorCode): ErrorCode {
  if (error instanceof Error && error.message === CONFIRM_REQUIRED_MESSAGE) {
    return "confirm-required";
  }
  if (error instanceof ApiError) {
    if (error.status === 401 || error.status === 403) return "not-allowed";
    if (error.status === 404) return "not-found";
    if (error.status === 409) return "conflict";
    if (error.status === 429) return "too-many-requests";
    if (error.status >= 500) return "service-unavailable";
  }
  return fallback;
}
