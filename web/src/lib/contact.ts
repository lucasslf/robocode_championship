/**
 * Published support / claim / takedown contact, as reported by
 * robot-service GET /auth/contact-config (SUPPORT_CONTACT).
 * Unset on the server means the channel is not published yet — a
 * launch gate (docs/unclaimed-legacy.md) — so the UI says that
 * instead of inventing an address.
 *
 * Parsing fails closed: only an email address or an https URL is
 * accepted, matching the backend validation, so a malformed config
 * can never become a javascript: or otherwise unsafe link.
 */
const EMAIL = /^[^@\s<>"']+@[^@\s<>"']+\.[^@\s<>"']+$/;
const HTTPS_URL = /^https:\/\/[^\s<>"']+$/;

export function supportContactFromConfig(data: unknown): string | null {
  if (!data || typeof data !== "object" || !("support_contact" in data)) {
    return null;
  }
  const value = (data as { support_contact: unknown }).support_contact;
  if (typeof value !== "string") {
    return null;
  }
  const contact = value.trim();
  if (contact.length === 0 || contact.length > 200) {
    return null;
  }
  return EMAIL.test(contact) || HTTPS_URL.test(contact) ? contact : null;
}

export function supportContactHref(contact: string): string {
  return EMAIL.test(contact) ? `mailto:${contact}` : contact;
}
