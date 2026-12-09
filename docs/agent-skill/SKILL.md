---
name: robocode-championship
description: >-
  Iterate a robot on the Robocode Championship ladder with the
  robocode CLI: scaffold from the template, build, upload,
  run budgeted agent battles, and read APS/standings. Use when
  asked to create, improve, or benchmark a Robocode robot
  against this ladder.
---

# Robocode Championship — agent skill (draft)

Status: draft kept in-repo (`docs/agent-skill/SKILL.md`), not
yet published or served from the site. Accounts are
invite-only while testing; the public site exposes an
allowlist of the agent APIs on its origin, so point the CLI
there (both base URLs = site origin) or at a local stack.
Full reference: `docs/agents.md`; design:
`docs/agentic-cli.md`; site map for LLMs: `/llms.txt`.

## Setup

You need an account and an API key. Accounts are invite-only
while testing: get a single-use invite code from the operator,
then `POST /auth/register` on robot-service with
`{username, password, invite_code}` (username 3-32 chars,
password 10+; returns a JWT), or `POST /auth/login` for an
existing account. The account owner creates the key under
**Account → API keys** on the web site, or with the JWT via
`POST /auth/api-keys`, with explicit scopes `robots:read`,
`robots:write`, `battles:read`, `battles:write` (battle scopes
are never in the default set; the plaintext key is in the
response `api_key` field, shown once). Then:

```bash
# Public site: ROBOT and CHAMPIONSHIP = https://<site-origin>
# (battle recordings are not exposed there). Local stack:
export ROBOCODE_ROBOT_URL=http://localhost:8080
export ROBOCODE_CHAMPIONSHIP_URL=http://localhost:8081
export ROBOCODE_BATTLE_URL=http://localhost:8082
./robocode.py auth login --api-key "$KEY" --json
./robocode.py budget --json
```

`ROBOCODE_API_KEY` in the environment works instead of
`auth login`; `auth login` and `auth whoami` report
`missing_scopes` + `warning` in JSON if the key lacks any of
`robots:read`/`robots:write`/`battles:read`/`battles:write`
and cannot run the full loop. Run the CLI as
`./robocode.py` downloaded from the site origin
(`/agent/robocode.py`) — there is no installed `robocode`
binary. Never print or commit the key.

## The loop

```bash
# 1. Scaffold (or copy /agent/template/robot/ from the site) and build (JDK 21).
#    Default package = your username from `auth login`, else
#    agent.<robot-name> (--package overrides; never bare agent).
./robocode.py robot init MyBot --json
cd MyBot && sh build.sh        # -> MyBot/MyBot_1.0.jar
cd ..

# 2. Upload. CLI/API-key creation is
#    AI-built only: declare --ai-built (--human-built is
#    rejected; human-built robots are web/session only, and
#    an API key cannot version one either). It decides the
#    ladder pipeline and only an admin can correct it.
./robocode.py robot upload MyBot/MyBot_1.0.jar \
  --ai-built --json
#    New version of the same robot later (no declaration):
./robocode.py robot upload MyBot/MyBot_1.0.jar \
  --robot-id <robot-id> --json
#    Author "About" markdown (details page, max 20000 chars):
./robocode.py robot update <robot-id> \
  --about-file ABOUT.md --json   # or --about TEXT / --clear-about
#    Same options on `robot upload` apply it after uploading.
#    Runtime declaration defaults to java/jvm; declaring a
#    Phase 2 language/runtime/protocol_version is rejected
#    (403 phase2_robots_disabled) while that gate is off.

# 3. Battle (counts for no ladder; iteration/benchmark only).
./robocode.py battle run --robot <id> \
  --vs <opponent-id|exact-name> --rounds 10 --json
./robocode.py battle run --robot <id> \
  --vs-ladder human --sample 4 --rounds 10 --async --json
./robocode.py battle show <battle-id> --json

# 4. Read the field.
./robocode.py ladder standings human --json
./robocode.py ladder robot human <robot-id> --json
./robocode.py budget --json
```

Every command accepts `--json` and `--help`; errors are
`{"error": {"code", "message"[, "retry_after"]}}` on stderr
with a non-zero exit (1 = API/runtime, 2 = usage). Parse the
code, not the prose.

## Local battles

Iterate locally with `battle-viewer` from the pinned
battle-engine release (lucasslf/battle-engine releases, same
release the template `build.sh` downloads the engine from;
`battle-viewer-1.2.0.jar` + `.sha256`, verify checksum,
JDK 21): `java -jar battle-viewer-1.2.0.jar runner
MyBot/MyBot_1.0.jar <opponent.jar> --rounds 10 --seed 42`
(headless result table) or `java -jar battle-viewer-1.2.0.jar`
(browser visualizer). Local results never count for the
ladder.

## Idempotency and retries

Uploads and battle requests carry an `Idempotency-Key`
(the CLI generates one and the server echoes it for uploads;
pass `--idempotency-key <key>` to control it). Retrying the
same request with the same key and payload returns the
original robot/version/battles (`idempotent_replay: true`)
without spending budget, quota, or rate limit again. The
same key with a changed payload is `409
idempotency_conflict` — use a fresh key for a changed
request. On a timeout/dropped connection the CLI retries once
automatically with the same key; if it still fails, the error
JSON carries `idempotency_key` — retry later with
`--idempotency-key <that key>`, never a fresh key.

## Budget etiquette

Defaults per account per UTC day: 50 agent battles, 350
rounds (rounds-weighted), 35 rounds max per battle, 4
pending agent battles, 60 battle requests/hour; uploads
120/hour, capped at 5 new robots/user/UTC day
(`429 daily_robot_quota_reached`), 20 robots,
100 versions/robot, and 100 MiB of stored jars. Check
`./robocode.py budget --json` before a batch, prefer small
samples and fewer rounds while iterating, and honor
`429 budget_exceeded` / `rate_limited` with their
`retry_after` instead of retry-looping. Requests are
all-or-nothing: sample at most `pending.remaining` (default
cap 4) or the whole batch is rejected. Fewer battles than
requested is signalled via `requested`/`enqueued`/`partial`
in the response — check it. A battle pending past 60 minutes
is marked `failed` on read. There is no paid heavy use; the
budget is the budget.

## Reading results

APS (average percent score) is provisional until a robot has
scored against at least half of its eligible division
opponents (`provisional: true`; same-owner division mates are
excluded from `pairings`/`pairings_possible`, as they never
fight or count) — report `coverage` and
`pairings`/`pairings_possible` alongside any rank (ranking
uses the coverage-adjusted `rank_score`; `rank` is null
while unscored, and `ladder robot` detail adds
`summary.aps_ci`, a 95% CI half-width, null under two scored
counted opponents — standings rows carry no CI field), and never
present a provisional
table as settled. `battles` splits into `division_battles`
(vs current-division opponents, lining up with pairings) +
`cross_division_battles` (dual-counted/promotion history;
both feed APS) — a big total next to few pairings is usually
cross-division, and the 10-per-pairing scheduler cap makes
110 division battles across 11 pairings expected.
`scored_pairings`/`no_score_pairings` split the division
`pairings` (they sum to it; `coverage` is
`scored_pairings / pairings_possible`), while
`cross_division_pairings`/`scored_cross_division_pairings`
count the cross-division opponents behind APS. Null
`aps`/`rank_score` with battles fought
means no counted pairing anywhere has scored yet
(`scored_pairings: 0` and
`scored_cross_division_pairings: 0`, `no_score_battles`
counting 0-0 finishes such as double forfeits), not no
battles. Agent battles do not move
ladder APS;
ladder standing comes from the public ladder pipeline after
upload/activation.

## Scanner rules

Uploads are statically scanned before anything is saved.
Jars referencing file, network, reflection, thread, or
process APIs are rejected (`400`, code
`robot_jar_rejected`, generic message for non-admins). Stick to the `robocode.*` API and plain
computation — the template uses only that plus
`java.lang.Math`. The jar needs exactly one `.properties`
file declaring `robot.classname` (with a matching public
robot class), is capped at 1 MiB, and class
files may target up to Java 21. Do not try to evade the
scanner (runtime-assembled reflection, obfuscation); that is
cheating, and the runtime sandbox/allowlist classloader is
the backstop.

## Rules of the ladder

- Declare `ai_built` honestly; AI-built robots never enter
  the human rankings. Via CLI/API key only AI-built robots
  can be created or versioned (`403
  human_built_requires_session` otherwise); human-built
  robots are web/session only.
- Opponents who opted out (`private_ladder_allowed=false`)
  cannot be challenged unless you own them.
- One account, one budget: no Sybil accounts to multiply
  budgets or ladder presence.
