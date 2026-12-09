# robocode_championship

Robot tank ladders: upload robot jars, compete on continuous public
ladders or finite private ladders, and keep a replayable recording of
every fight. (Tournaments and public championships were removed
2026-12-04 to focus on the ladders.)

Originally built in 2021 and dormant for years, the project was revived
in late 2026: the stack was modernized and the original Robocode engine
was replaced with a lean, clean-room core
([battle-engine](https://github.com/lucasslf/battle-engine), pinned
release jar) built for this system. Existing Java robot jars keep working unchanged.

## Current status

A Next.js web shell (`web/`) covers registration/login
(invite-gated while testing, see below),
robot management (upload, versions, settings), finite private
ladders (pick robot versions, battles per pairing, participant-only
results), and public human/AI/mega ladders with access/main
divisions. It talks to
backend services server-side only. Accounts and auth exist in
robot-service (JWT login, API keys); robot and championship write
endpoints enforce auth, public results and standings are
guest-readable, and private ladders are visible only to participants.

What works today:

- Robot catalog with jar upload, including a malicious-code static scan
  at submission time.
- Finite private ladders with round-robin pairings and
  version-pinned entries, event-sourced on Kafka. A battle that
  fails before it starts (transient infra) is retried a bounded
  number of times with the attempt/reason visible on the ladder
  page; a battle that started always finishes by result or
  forfeit and is never rerolled.
- Battle results persisted in championship-service (SQLite read model)
  with APS standings and battle/private-ladder result queries.
- Battles run in-process on the new engine; every battle produces a
  turn-by-turn recording stored in MongoDB.
- The engine is deterministic (same config and seed, same recording) and
  configurable: arena size, rounds, robot count, and rules are settings,
  not hardcoded defaults.
- Engine fidelity against the original Robocode is actively measured
  with real robot jars; several probe-verified fix passes have landed,
  and residual differences remain. Competitive parity is a goal, not a
  claim yet. See the battle-engine repo README for the fidelity log.

Not yet: a recording visualizer and runtime sandboxing (see
"Security posture" below).

## Architecture

| Component | Stack | Responsibility |
| --- | --- | --- |
| `web` | Next.js, TypeScript | Browser UI. Only public-facing component; calls backend services server-side, session JWT in an httpOnly cookie. |
| `robot-service` | Python, Flask, MySQL, Kafka | Robot catalog and jar upload. Scans uploads, stores robots, emits robot state events. |
| `championship-service` | Python, Flask, Kafka, SQLite | Public/private ladders, event-sourced. Generates pairings, emits battle-created events, persists battle results and computes APS standings. (Name kept from the original championship feature.) |
| `battle-service` | Java 21, Spring Boot, MongoDB, Kafka | Runs battles on the in-process engine, downloads robot jars, stores recordings, emits battle results. |
| `battle-engine` (external) | Pure Java 21, zero dependencies | The lean battle core, in lucasslf/battle-engine, consumed as a pinned checksum-verified release jar. Provides the `robocode.*` API robot jars were compiled against and records every battle turn by turn. |

Flow: a robot upload lands in robot-service and is announced on Kafka;
battle-service downloads the jar. Creating a private ladder validates
its robots; starting it emits one battle-created event per pairing.
Battle-service runs each battle on the engine, stores the recording in
MongoDB (`battle_recordings`, one document per event), and announces the
result.

Recordings are JSON Lines, one event per line, replayable with the
`RecordingReader` tool. A 35-round recording is roughly 42 MB, so
retention pruning (below) keeps only recent replays.

## No vendored Robocode

This repository contains no Robocode code and no Robocode jars.

Earlier versions vendored Robocode 1.9.3.9 (EPL-1.0) and its
dependencies (Apache BCEL, PicoContainer) in a separate battle-runner
module. That module and all vendored jars were deleted when the new
engine replaced Robocode entirely. The `robocode.*` API in
battle-engine is a clean-room reimplementation — signatures and
observed behavior only — so existing robot jars run unchanged without
shipping any Robocode code. See `THIRD-PARTY-NOTICES.md`.

Robot jars are JVM bytecode, so Java, Kotlin, Scala, and Groovy robots
all work as long as the jar is self-contained (shade your runtime
dependencies in).

Robot painting (`onPaint` / `getGraphics()`), console output, debug
properties, and robot colors are captured into the recording
(schema v2, bounded — see docs/recording-schema.md) and rendered
by the replay visualizer.

## Security posture

Uploaded jars are scanned at submission time
(`robot-service/robot_service/infra/scanner.py`): the scan rejects jars
that reference dangerous APIs or break structural limits, before the
robot is saved or announced. Already-stored jars can be audited with the
read-only backfill `python robot-service/scripts/scan_stored_robots.py`,
which reports hits and never deletes anything.

That scan is layer one only. Battles run in a separate
battle-runner role: per-battle sandbox JVM under a leased UID
with a firewall `OUTPUT DROP`, custom seccomp profile,
resource limits, jar hash verification, and recording
validation with score recomputation
(`docs/battle-runner-service.md`). Phase 1 is contained, not
strictly anti-cheating: engine and robots still share a JVM,
so ranked results rely on honor declaration, recording
audits, and takedown until Phase 2 moves each robot to its
own process. See `docs/public-launch-checklist.md`.

## Plan

Phase 1 — the full ladder app, JVM only:

- Define and build the app: user registration, robot upload flow, and
  the whole user flow. Accounts, ownership, and visibility are the new
  parts; private ladders (only friends, or only your own bots) map
  onto what championship-service already does.
- A main public ladder alongside the private ones, with separate human
  and AI standings: AI-built bots fight the human field as opponents but
  never enter human rankings, and "AI-assisted" is a disclosure tag.
  Declaration is honor-based at launch.
- Runtime sandboxing and anti-cheat designed in before the public/AI
  ladder opens: recordings are the audit trail, plus submission
  integrity, rate limits, and quotas.
- A recording visualizer, so fights are watchable, not just replayable
  data.

Phase 2 — a separate project, only once Phase 1 works end to end:
make the platform language-agnostic by running robots out of process
over a small per-turn protocol (Python SDK first). This also becomes
the structural sandboxing fix.

Later: an API/CLI so agents can run the whole loop — upload a robot,
run battles, read results, iterate — with rate limits, quotas, and
battle budgets designed in first, since unlimited agent access would
mean heavy compute and storage costs.

## Running locally

The full stack runs with Docker Compose (Kafka, MySQL, MongoDB, web, and
the three backend services):

```bash
docker compose up -d --build
bash scripts/smoke-test.sh
docker compose down -v
```

Web listens on port 3000, robot-service on 8080, and
championship-service on 8081. In production only Caddy is public;
it serves the web app plus an allowlist of agent-API routes
proxied to robot/championship (invite-gated, `docs/agents.md`),
while the backend ports themselves are for local development.
The smoke test needs the smoke robot jars built first; see
`smoke-test/README.md` for the exact steps, including the `.env`
credentials the database expects.

### Accounts and auth

Accounts live in robot-service. Registration is invite-gated while
testing (`REGISTRATION_INVITE_REQUIRED`, default `true`; invites
expire after 7 days by default) and opens to the public at launch by
flipping that flag to `false` — see
`docs/public-launch-checklist.md` section 3. Roles are `admin` and
`player`.
Login returns an Ed25519 JWT (`Authorization: Bearer <token>`, 24h by
default) signed only by robot-service; other services verify with the
public key and cannot mint tokens. Changing/resetting a password
revokes all existing JWTs. Programmatic access uses scoped
(`robots:read`/`robots:write`, plus opt-in
`battles:read`/`battles:write` for the agent battle API —
see `docs/agents.md`), expirable per-user API keys
(hash-only storage, shown once at creation). API keys never carry
admin powers, even on an admin account: credential management, the
admin endpoints, legacy-import waivers, owner assignment, `ai_built`
correction, and acting on another user's robot all require a
session (JWT) login, so a leaked key keeps only ordinary owner
powers over its owner's own robots.
Endpoints: `POST /auth/register`, `GET /auth/registration-config`
(public; reports whether an invite code is currently required, so
the web UI can adapt), `POST /auth/login`, `GET /auth/me`,
`POST /auth/password`, `POST /auth/password-reset` (admin-issued
one-time token via `POST /admin/users/<id>/password-reset`),
`POST /auth/invites` (admin), and `POST|GET|DELETE /auth/api-keys`.

Configuration via environment (compose passes these through from
`.env`):

- `AUTH_SECRET_KEY` — robot-service only, at least 32 characters.
  The Ed25519 signing key is derived from it unless
  `AUTH_SIGNING_PRIVATE_KEY` (base64url 32-byte seed) is set.
  Never give either to another service.
- `AUTH_VERIFY_PUBLIC_KEY` — Ed25519 public key (base64url) for
  championship-service. Generate/derive both with
  `scripts/auth-keys.py` (`--generate` or `--from-secret`).
- `ADMIN_USERNAME` / `ADMIN_PASSWORD` — seed the first admin at
  startup if that username does not exist yet. The admin then creates
  invite codes for everyone else. Remove `ADMIN_PASSWORD` from the
  environment after seeding.
- `AUTH_TOKEN_TTL_HOURS` — optional token lifetime (default 24).
- `REGISTRATION_INVITE_REQUIRED` — robot-service only, default
  `true` (invite-only while testing). Set `false` at public launch
  to open registration; invalid values fail closed (invite stays
  required). The web UI follows via `GET /auth/registration-config`,
  so this is the only knob to flip.
- `DONATIONS_URL` — web only, optional. Https URL of a voluntary
  donations page linked from the ladder page; unset (default) or
  invalid hides the card. Donations cover hosting and maintenance
  only and buy no competitive advantage.
- `PHASE2_ROBOTS_ENABLED` — battle-runner + robot-service,
  default `false` (Phase 2 out-of-process robots kill-switch,
  `docs/phase2-design.md`, `docs/phase-1.5-agentic.md`). While
  off, no Phase 2 protocol path is reachable in the runner and
  robot-service rejects Phase 2 language/runtime/protocol
  declarations at upload; invalid values fail closed (stay
  off). Enabling it today only unblocks the slice-1 protocol
  codec and storing a `protocol_version=1.0` declaration on a
  Java jar — it does not wire Phase 2 into battles or
  scheduling, non-Java uploads are still rejected, and Phase 1
  behaviour is unchanged either way.
- `EVENT_SIGNING_PRIVATE_KEY_<SERVICE>` +
  `EVENT_VERIFY_PUBLIC_KEYS` — per-producer Ed25519 Kafka event
  signing (issue #83, advisory F3). Generate with
  `python3 scripts/event-signing-keys.py --generate`. Compose
  maps each `EVENT_SIGNING_PRIVATE_KEY_CHAMPIONSHIP_SERVICE` /
  `_BATTLE_SERVICE` / `_ROBOT_SERVICE` into only that service's
  container (as `EVENT_SIGNING_PRIVATE_KEY`); every service
  gets the public-key ring `EVENT_VERIFY_PUBLIC_KEYS`
  (comma-separated `key-id=base64url-public-key`), so consumers
  can verify but cannot forge another producer's events.
  Signed headers bind a timestamp + nonce; consumers reject
  events older than `EVENT_SIGNING_MAX_AGE_SECONDS` (default
  48h) as replays. Compose carries dev-only default keys for
  local/smoke; production requires real keys in `.env` (source
  them from SSM like `AUTH_SECRET_KEY`). Rotate by adding
  `<service>/v2=<new public key>` to the ring everywhere,
  flipping that producer's private key + `EVENT_SIGNING_KEY_ID`
  (set per-service in compose), then dropping the old entry.
  **Migrating from the old HMAC ring** (`EVENT_SIGNING_KEYS`,
  which every service held, so any one could forge any event):
  1. Before deploying this change, add the generated
     `EVENT_SIGNING_PRIVATE_KEY_*` + `EVENT_VERIFY_PUBLIC_KEYS`
     lines to the host `.env`/SSM, keep the existing
     `EVENT_SIGNING_KEYS`, and set
     `EVENT_SIGNING_ALLOW_LEGACY_HMAC=true`. Deploying without
     the new keys and without the flag stops event flow
     (producers refuse to emit unsigned, consumers reject).
  2. Deploy; producers sign Ed25519, consumers accept both
     while in-flight HMAC events drain. Legacy accepts are
     logged (`Accepted ... via legacy HMAC`).
  3. Once no legacy accepts appear, set
     `EVENT_SIGNING_ALLOW_LEGACY_HMAC=false`, remove
     `EVENT_SIGNING_KEYS` from `.env`/SSM, and restart/redeploy.
     Until this step, any holder of the old ring can still
     forge any producer — do not leave the flag on.

### Robots and ownership

Creating a robot requires uploading its jar plus an explicit `ai_built`
declaration (`true`/`false`); API-key (CLI/agent) creation is AI-built
only (`ai_built=true` enforced server-side, `403
human_built_requires_session` otherwise, including version uploads to
a human-built robot), so human-built robots are web/session only. The
name is inferred from the jar's `robot.classname` unless provided,
and names are unique per owner.
Reads (`GET /robots/`, `GET /robots/<id>`, versions) are guest-readable;
writes require auth and are owner-only (admin override). Catalog lists
are bounded: `GET /robots/` and `GET /robots/<id>/versions` take
`?limit=` (default 100, max 200) and `?offset=`, return the same bare
JSON array as before, and carry the filtered total in `X-Total-Count`
(with `X-Limit`/`X-Offset` echoing the effective page); batch id reads
(`GET /robots/<id>,<id>`, `GET /robots/versions?ids=`) accept at most
200 ids per request. Internal callers that need the whole catalog
(membership sync, web ladder picker, CLI) page/chunk through.
Endpoints:
`POST /robots/`, `PATCH /robots/<id>` (rename, `ladder_participation`,
`private_ladder_allowed`; `ai_built` correction is admin-only),
`DELETE /robots/<id>` (soft delete), `POST /robots/<id>/versions`
(new jar; activates by default, `activate=false` to stage it),
`POST /robots/<id>/versions/<version_id>/activate`. Exactly one version
is active per robot; activating re-emits `RobotCreated` with the new jar
URL (additive `owner_id`/`ai_built`/`version_*` fields). Private-ladder
permission defaults to allowed (opt-out).

### Admin janitor

Admins get a web `/admin` page (nav link and page are admin-only) and
admin-JWT APIs: `GET /admin/users`, `DELETE /admin/users/<id>`,
`POST /admin/users/<id>/reactivate`, `GET /admin/robots`
(`?include_deleted=true`), `DELETE /admin/robots/<id>`,
`GET /admin/invites`, `DELETE /admin/invites/<id>` on robot-service,
plus `GET /championship/admin` (private ladders) and the existing
creator-or-admin `DELETE /championship/<id>` on championship-service.
Removing a user deactivates rather than hard-deletes: the account and
battle history stay, login stops immediately, API keys are revoked, and
the user's robots are soft-deleted with ladder participation off.
Reactivating restores login only. Championship-service re-checks the
account against robot-service on authenticated requests, so
deactivation and role changes take effect there immediately instead of
at JWT expiry (writes fail closed with 503 if robot-service is down).

### Public ladders

Human, AI, and mega ladders run from the `ai_built` declaration.
Robots with `ladder_participation` on and an active version enter the
access division of their specific ladder plus mega; the main division
is capped (default 50) and promotion/relegation runs weekly (top/bottom
5 swap; vacancies fill without relegation). Activating a new version
vacates any main spot and requalifies from access with a clean record.
The scheduler tops up missing pairings first, then low-count pairings
(default target 3 battles per pairing); human-vs-human battles count
for human + mega and AI-vs-AI for AI + mega, so no pairing runs twice.
Access battles run 10 rounds, main battles 35. Standings show APS,
pairings (distinct division opponents faced, out of the other robots
in the division; cross-division battles do not count toward pairings),
battles, and a provisional flag until a robot has faced at least half
of its division opponents.

Endpoints: `GET /public-ladders/` and
`GET /public-ladders/<human|ai|mega>/standings` (guest-readable);
`POST /public-ladders/sync|schedule|promote` (admin triggers; schedule
takes an optional `limit`, promote an optional `force`);
`GET /public-ladders/admin/feeder-report` (admin-only feeder/throw
flags, see docs/feeder-detection.md). Compose sets
`PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS=3600` so the stack schedules
hourly and promotes when due. Other knobs:
`PUBLIC_LADDER_MAIN_CAP`, `PUBLIC_LADDER_PROMOTION_COUNT`,
`PUBLIC_LADDER_PROMOTION_INTERVAL_DAYS`, `PUBLIC_LADDER_ACCESS_ROUNDS`,
`PUBLIC_LADDER_MAIN_ROUNDS`, `PUBLIC_LADDER_BATTLES_PER_PAIRING`,
`PUBLIC_LADDER_SCHEDULER_BATCH_LIMIT`,
`PUBLIC_LADDER_SCHEDULER_MAX_PENDING`,
`PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES` (default 60; must
exceed worst-case queue+run for 35-round battles). Sandbox battle
deadline scales with rounds: `max(BATTLE_DEADLINE_SECONDS` (180),
`rounds * BATTLE_DEADLINE_PER_ROUND_SECONDS` (25))`.

### Hardening

- **Recording retention** (battle-service): an hourly scheduled prune
  deletes recordings older than `RECORDING_RETENTION_KEEP_DAYS`
  (default 30) or beyond the newest
  `RECORDING_RETENTION_MAX_RECORDINGS` (default 500); 0 disables a
  rule. Recordings behind an active ladder Watch link (latest
  counted battle per pairing) are protected from pruning, newest
  links first, up to `RECORDING_RETENTION_MAX_PROTECTED_RECORDINGS`
  (default 2000; 0 disables protection); if the linked set cannot
  be fetched from championship-service the prune is skipped, and a
  linked recording that is purged anyway has its Watch link hidden
  instead of going dead. Only replay events are deleted, never
  battle results.
- **Quotas are atomic**: robot/version/storage/API-key caps lock
  the owner row, and championship battle budgets (agent, private
  ladder create/start, public scheduler pending, promotion main
  cap) reserve under a DB quota anchor, so concurrent requests
  cannot both pass a check-then-act quota. Private-ladder starts
  pre-create their pending battle records as the reservation.
- **Rate limits** (robot-service, in-process sliding windows — correct
  for the single-instance v1; move to a shared store before scaling
  out): login `LOGIN_RATE_LIMIT_PER_MINUTE` (default 20 per
  client-IP+username), registration `REGISTER_RATE_LIMIT_PER_HOUR`
  (default 20 per client IP), API keys
  `API_KEY_RATE_LIMIT_PER_MINUTE` (default 600 per key). Exceeding a
  limit returns 429 with `Retry-After`; 0 disables a limit. Caddy
  overwrites `X-Forwarded-For` with the real client IP (web forwards
  that hop server-side) and both Python services trust it only when
  `TRUST_PROXY_HEADERS=true` (production compose sets this; the
  services are internal-only there).

## Deploying (production)

Single-host production uses the base compose file plus the production
override, which adds Caddy (automatic HTTPS) as the only public
component:

```bash
cp .env.example .env   # then fill in real secrets, chmod 600 .env
docker compose -f docker-compose.yml -f docker-compose.prod.yml \
    up -d --build
```

Required `.env` values: `DOMAIN`, `AUTH_SECRET_KEY` (32+ chars,
robot-service only), `AUTH_VERIFY_PUBLIC_KEY` (see `scripts/auth-keys.py`),
`EVENT_SIGNING_PRIVATE_KEY_*` + `EVENT_VERIFY_PUBLIC_KEYS`
(per-producer Ed25519 Kafka signing, see above),
`MYSQL_ROOT_PASSWORD`, `MYSQL_DATABASE`, `MYSQL_USER`,
`MYSQL_PASSWORD` (compose fails fast if one is missing). Optional:
`ADMIN_USERNAME`/`ADMIN_PASSWORD` to seed the first admin (remove the
password after seeding) and the hardening knobs above. Only Caddy
publishes ports (80/443); web, backend services, MySQL, MongoDB, and
Kafka stay on internal compose networks (Caddy reaches
robot/championship for the agent-API allowlist over a dedicated
internal `agent-api` network; battle-service and admin/internal
endpoints are never proxied). State lives in named
volumes (database, recordings, uploaded jars, Kafka, Caddy certs),
containers restart `unless-stopped`, and logs rotate at 10 MB × 3.
Point the domain's DNS at the host before first start so Caddy can
issue its certificate. Needs Docker Compose v2.24+ (the override uses
`!override` to replace dev ports/bind mounts). Production monitoring
(disk, backup age, battle stalls, restart loops, deploy failure,
external uptime) is in `docs/monitoring-alerting.md`.

## Testing and CI

Every PR runs `.github/workflows/smoke-test.yml` (workflow "Smoke
test"), five jobs in parallel:

| Job | What it runs |
| --- | --- |
| Python tests | pytest for robot-service and championship-service, with coverage, plus `ruff check --select F` (pyflakes rules only) |
| Battle-engine self-test | Fetches + checksum-verifies the pinned battle-engine release jar on JDK 21 and 25 (production sandbox runtime), and diffs the public classes in the engine's allowed JDK packages against `scripts/allowed-jdk-packages-jdk25.txt` (#246); engine self-test runs in its own repo CI |
| Battle-service tests | `mvn -f battle-service/pom.xml test` — JUnit 5 + Mockito, on JDK 21 and JDK 25 (production runtime, #246) |
| Web build | `npm ci`, typecheck, and production build in `web/` |
| Smoke test | Full stack from docker-compose (plus production-override validation), the allowed-JDK-packages snapshot check inside the battle-runner image (#246), the happy path (`scripts/smoke-test.sh`), then the failure path and the 3-robot case (`scripts/smoke-test-extended.sh`) |

Run the suites locally:

```bash
# Python (from the repo root; each service has its own requirements.txt)
python -m pytest robot-service/test -q
python -m pytest championship-service/test -q
python -m pytest cli/test -q

# Battle-service unit tests need the pinned engine jar installed first
sh scripts/fetch-battle-engine.sh build/battle-engine.jar
mvn -B install:install-file -Dfile=build/battle-engine.jar \
  -DgroupId=lucasslf -DartifactId=battle-engine -Dversion=1.2.0 \
  -Dpackaging=jar -DgeneratePom=true
mvn -B -f battle-service/pom.xml test
```

Known limits: battle-service's happy path (running a battle in-process
on the engine) is covered by a unit test that compiles two test robots,
jars them, runs a short fixed-seed battle, and checks the
BattleFinished event plus a replayable recording — but a full 50-round
battle is covered only by the end-to-end smoke test.

## License

Apache License 2.0; see `LICENSE` and `THIRD-PARTY-NOTICES.md`.
"Robocode" is used nominatively, to describe compatibility; this
project is not affiliated with Robocode, and a future public ladder
will run under its own name.
