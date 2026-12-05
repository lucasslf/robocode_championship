/** API-key scopes (robot-service API_KEY_SCOPES). Battle scopes are
 * never default: a key only spends agent battle budget when its
 * creator explicitly asked for them (docs/agents.md). */
export const API_KEY_SCOPES = [
  { value: "robots:read", label: "robots:read — list/read your robots", defaultChecked: true },
  { value: "robots:write", label: "robots:write — upload robots/versions", defaultChecked: true },
  { value: "battles:read", label: "battles:read — read agent battle results/budget", defaultChecked: false },
  { value: "battles:write", label: "battles:write — run agent battles (spends budget)", defaultChecked: false },
] as const;

const KNOWN = new Set<string>(API_KEY_SCOPES.map((scope) => scope.value));

/** Keep only known scopes, de-duplicated, in canonical order. */
export function parseApiKeyScopes(values: unknown[]): string[] {
  const picked = new Set(
    values.filter((value): value is string => typeof value === "string" && KNOWN.has(value)),
  );
  return API_KEY_SCOPES.map((scope) => scope.value).filter((value) => picked.has(value));
}
