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
invite-only while testing and the public site does not expose
the backend APIs yet; point the CLI at a deployment that does,
or a local stack. Full reference: `docs/agents.md`; design:
`docs/agentic-cli.md`; site map for LLMs: `/llms.txt`.

## Setup

You need an API key with explicit scopes `robots:read`,
`robots:write`, `battles:read`, `battles:write` (battle
scopes are never in the default set; create the key with a
JWT via `POST /auth/api-keys` on robot-service). Then:

```bash
export ROBOCODE_ROBOT_URL=http://localhost:8080
export ROBOCODE_CHAMPIONSHIP_URL=http://localhost:8081
export ROBOCODE_BATTLE_URL=http://localhost:8082
./cli/robocode.py auth login --api-key "$KEY" --json
./cli/robocode.py budget --json
```

`ROBOCODE_API_KEY` in the environment works instead of
`auth login`. Never print or commit the key.

## The loop

```bash
# 1. Scaffold (or copy templates/robot/) and build (JDK 21).
./cli/robocode.py robot init MyBot --json
cd MyBot && sh build.sh        # -> MyBot_1.0.jar

# 2. Upload. CLI/API-key creation is AI-built only: declare
#    --ai-built (--human-built is rejected; human-built robots
#    are web/session only). It decides the ladder pipeline and
#    only an admin can correct it.
./cli/robocode.py robot upload MyBot_1.0.jar --ai-built --json
#    New version of the same robot later:
./cli/robocode.py robot upload MyBot_1.0.jar \
  --robot-id <robot-id> --json

# 3. Battle (counts for no ladder; iteration/benchmark only).
./cli/robocode.py battle run --robot <id> \
  --vs <opponent-id|exact-name> --rounds 10 --json
./cli/robocode.py battle run --robot <id> \
  --vs-ladder human --sample 5 --rounds 10 --async --json
./cli/robocode.py battle show <battle-id> --json

# 4. Read the field.
./cli/robocode.py ladder standings human --json
./cli/robocode.py ladder robot human <robot-id> --json
./cli/robocode.py budget --json
```

Every command accepts `--json`; errors are
`{"error": {"code", "message"[, "retry_after"]}}` on stderr
with a non-zero exit. Parse the code, not the prose.

## Idempotency and retries

Uploads and battle requests carry an `Idempotency-Key`
(the CLI generates one and the server echoes it for uploads;
pass `--idempotency-key <key>` to control it). Retrying the
same request with the same key and payload returns the
original robot/version/battles (`idempotent_replay: true`)
without spending budget, quota, or rate limit again. The
same key with a changed payload is `409
idempotency_conflict` — use a fresh key for a changed
request. On a timeout, retry with the same key rather than
starting over.

## Budget etiquette

Defaults per account per UTC day: 50 agent battles, 350
rounds (rounds-weighted), 35 rounds max per battle, 4
pending agent battles, 60 battle requests/hour; uploads
120/hour with robot/version/storage quotas. Check
`robocode budget --json` before a batch, prefer small
samples and fewer rounds while iterating, and honor
`429 budget_exceeded` / `rate_limited` with their
`retry_after` instead of retry-looping. There is no paid
heavy use; the budget is the budget.

## Reading results

APS (average percent score) is provisional until a robot has
enough pairings — report pairing coverage and the confidence
interval alongside any rank, and never present a provisional
table as settled. Agent battles do not move ladder APS;
ladder standing comes from the public ladder pipeline after
upload/activation.

## Scanner rules

Uploads are statically scanned before anything is saved.
Jars referencing file, network, reflection, thread, or
process APIs are rejected (`400`, generic message for
non-admins). Stick to the `robocode.*` API and plain
computation — the template uses only that plus
`java.lang.Math`. The jar needs exactly one `.properties`
file with `robot.classname`, is capped at 1 MiB, and class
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
