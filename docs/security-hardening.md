# Internal network & container hardening (issue #103)

Adversarial review 2026-12-04, security findings 12/13/15.

## Done

- **Segmented compose networks** (`docker-compose.yml`): `frontend`
  (caddy↔web), `backend` (web/championship→APIs), `events` (Kafka),
  `db` (robot-service↔MySQL only), `mongo` (battle roles↔Mongo
  only), `jars` (runner→robot-service jar fetch; runner cannot reach
  web/championship), `egress` (battle roles→S3/IMDS),
  `caddy-egress` (caddy only, ACME/inbound). All except
  `egress`/`caddy-egress` are `internal: true` — including
  `frontend`, so web has no egress and cannot reach IMDS (#155);
  the deploy host firewall (`scripts/deploy-host.sh`,
  `ROBOCODE-IMDS` chain in `DOCKER-USER`) additionally drops
  container traffic to 169.254.169.254 / fd00:ec2::254 except
  from the battle `egress` subnet, and the deploy health check
  verifies web cannot reach IMDS. A dev-only
  `host-access` network keeps published ports reachable locally
  and is removed by the prod override (`!override`). A compromised container
  reaches only what it needs.
- **Agent-API exposure** (prod override + `Caddyfile`): Caddy
  proxies an exact allowlist of agent routes (invite-gated
  register/login, JWT-only API-key management, robot
  catalog/upload, `/api/v1` battles/budget/openapi, public-ladder
  standings) to robot/championship over a dedicated internal
  `agent-api` network joining only caddy + those two services —
  caddy still cannot reach battle-service, and admin/internal
  endpoints (invite creation, private-ladder writes, ladder
  triggers, health, jar downloads, recordings) are answered 404
  at Caddy and never proxied. The route set is pinned by
  `scripts/check-caddy-routes.py` and syntax-validated in CI
  with the pinned Caddy image. Body caps at Caddy (16 KB JSON,
  2 MB uploads) sit in front of the services' own limits, and
  Caddy overwrites `X-Forwarded-For` with the real client
  address on every upstream; both Python services trust it only
  under `TRUST_PROXY_HEADERS=true` (prod) and bucket rate limits
  by its last hop, so clients cannot spoof their bucket. Two
  API GETs share a path with web pages and require
  `Accept: application/json` (the CLI sends it) to reach the
  backend.
- **Non-root app containers**: robot/championship entrypoints chown
  state volumes then `setpriv` to uid 10001; battle API role drops
  to uid 10002; web already ran as `nextjs`. Battle **runner
  supervisor stays root by design** (drops sandbox JVMs to uid
  10001, installs the sandbox firewall).
- **Prod container limits** (`docker-compose.prod.yml`): `cap_drop:
  ALL` with only the caps each entrypoint needs, `no-new-privileges`,
  `read_only` + tmpfs `/tmp` for web/python/battle-API, `mem_limit`
  and `pids_limit` on every service.
- **No hardcoded DB password fallback**: `DATABASE_URL` is required;
  dev compose sets an explicit dev value, prod sets it from `.env`.
- **Actions trust**: smoke workflow token is `contents: read`;
  all actions SHA-pinned in both workflows; deploy already
  master-ref-only with OIDC (no stored AWS keys).
- **Secrets/deps hygiene**: Dependabot (actions/pip/npm/maven/
  docker), `spring-boot-devtools` removed from the prod jar, AWS
  account/instance IDs scrubbed from public docs.

## Residuals (documented, accepted for now)

- **Mongo has no auth.** It is reachable only from the two battle
  roles on the `mongo` network. Enabling auth on the existing prod
  volume needs a one-time user-creation migration; do it before
  public launch if the network model changes.
- **Data containers** (MySQL/Mongo/Kafka) keep default caps: their
  upstream entrypoints need them for first-boot ownership fixes.
  They have mem/pids limits and `no-new-privileges`.
- **Base images are tag-pinned, not digest-pinned**; Dependabot
  docker updates keep them moving. Digest pinning is a follow-up.
- **`ADMIN_PASSWORD` seed**: after first startup, remove it from
  the host `.env` (seed is a no-op once the admin exists, but the
  plaintext should not linger). Checklist item in
  `docs/aws-auto-deploy.md`.
- **Deploy role trust** includes the `production` environment
  subject; add required reviewers on that environment or drop the
  subject so only the master ref can assume the role.
