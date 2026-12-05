/**
 * Voluntary donations placeholder, gated on the DONATIONS_URL
 * environment variable (web service only). Unset or invalid means
 * the donations card is not rendered at all: there is no donation
 * provider wired up yet, so the ladder page must not show a dead or
 * placeholder link. Setting DONATIONS_URL to the provider's hosted
 * donation page turns the card on with no code change.
 *
 * Validation fails closed, like the registration gate: only an
 * absolute https URL without embedded credentials is accepted.
 * Anything else (http, javascript:, relative paths, typos) hides
 * the card instead of rendering a link visitors should not trust
 * with a payment.
 */
export function donationsUrlFromEnv(
  value: string | undefined,
): string | null {
  const trimmed = value?.trim();
  if (!trimmed) return null;
  let url: URL;
  try {
    url = new URL(trimmed);
  } catch {
    return null;
  }
  if (url.protocol !== "https:") return null;
  if (!url.hostname) return null;
  if (url.username || url.password) return null;
  return url.href;
}
