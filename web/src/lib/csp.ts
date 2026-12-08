/**
 * Content-Security-Policy for one response (issue #249).
 *
 * Scripts are nonce-based: Next.js reads the nonce from the request
 * CSP header set in `src/proxy.ts` and stamps it on the framework
 * scripts, page bundles and inline hydration scripts it emits, so
 * `script-src` needs no `'unsafe-inline'` and an injected inline
 * script (which cannot know the per-request nonce) is blocked.
 * `'strict-dynamic'` lets those nonce-trusted scripts load the
 * chunks they need; `'self'` stays as a fallback for browsers
 * without strict-dynamic support.
 *
 * Styles keep `'unsafe-inline'`: React `style={{...}}` props render
 * as style *attributes*, which a nonce cannot authorize (nonces only
 * cover `<style>` elements), so dropping it would break inline
 * styles such as the battle visualizer's. Style injection is a far
 * smaller risk than script injection and the issue only targets
 * scripts.
 *
 * Development adds `'unsafe-eval'`, which Next.js/React Refresh
 * need for HMR; production never gets it.
 */
export function buildContentSecurityPolicy(
  nonce: string,
  options: { development?: boolean } = {},
): string {
  const scriptSrc = [
    "'self'",
    `'nonce-${nonce}'`,
    "'strict-dynamic'",
    ...(options.development ? ["'unsafe-eval'"] : []),
  ].join(" ");
  return [
    "default-src 'self'",
    `script-src ${scriptSrc}`,
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data:",
    "connect-src 'self'",
    "object-src 'none'",
    "frame-ancestors 'none'",
    "base-uri 'self'",
    "form-action 'self'",
  ].join("; ");
}
