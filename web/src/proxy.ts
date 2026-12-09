import { NextResponse, type NextRequest } from "next/server";

import { buildContentSecurityPolicy } from "@/lib/csp";

/**
 * Per-request nonce CSP (issue #249). Next.js 16 renamed the
 * middleware convention to `proxy`; this runs before rendering,
 * which is where the nonce has to be created. `headers()` in
 * next.config.ts cannot do per-request nonces, so the CSP lives
 * here and the static security headers stay in next.config.ts.
 *
 * The nonce goes on the forwarded request headers (both `x-nonce`
 * and inside the CSP) so Next.js can stamp it on its own scripts
 * while rendering, and on the response so the browser enforces it.
 */
export function proxy(request: NextRequest): NextResponse {
  const nonce = Buffer.from(
    crypto.getRandomValues(new Uint8Array(16)),
  ).toString("base64");
  const csp = buildContentSecurityPolicy(nonce, {
    development: process.env.NODE_ENV === "development",
  });

  const requestHeaders = new Headers(request.headers);
  requestHeaders.set("x-nonce", nonce);
  requestHeaders.set("Content-Security-Policy", csp);

  const response = NextResponse.next({
    request: { headers: requestHeaders },
  });
  response.headers.set("Content-Security-Policy", csp);
  return response;
}

export const config = {
  // Everything except Next's static assets and the favicon, which
  // need no CSP and should not pay for a nonce per file. Pages are
  // dynamically rendered (the layout reads the session cookie), so
  // the nonce stamped during rendering always matches the header.
  matcher: "/((?!_next/static|_next/image|favicon.ico).*)",
};
