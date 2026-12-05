/**
 * Validate a post-login return path (issue #161, UX 5). Only
 * same-site absolute paths are honored; anything else (external
 * URLs, protocol-relative //host, backslash tricks, control
 * characters, the auth pages themselves) falls back to null so
 * the caller uses its default landing page.
 */
export function safeNextPath(value: unknown): string | null {
  if (typeof value !== "string") return null;
  const path = value.trim();
  if (!path.startsWith("/") || path.startsWith("//")) return null;
  if (path.includes("\\") || /[\u0000-\u001f\u007f]/.test(path)) {
    return null;
  }
  const pathname = path.split(/[?#]/)[0];
  if (
    pathname === "/login" ||
    pathname === "/register" ||
    pathname === "/reset-password"
  ) {
    return null;
  }
  return path;
}
