# Agentic flow: CLI, API, and agent docs — plan

Status: proposal, 2026-12-04. First slice implemented
(API-key auth on championship-service with battles:read/write
scopes, POST /battles + GET /battles/<id> + GET /budget under
/api/v1, daily rounds-weighted budget + pending caps enforced
before enqueue, Idempotency-Key on battle requests, stable error
codes, OpenAPI at /openapi.json, and the `cli/robocode.py` CLI
with --json everywhere; see docs/agents.md). Prep slice since:
upload idempotency (optional Idempotency-Key on robot/version
upload, CLI sends one), llms.txt at the site root, robot
template (templates/robot/) + `robot init`, and an in-repo
draft agent skill (docs/agent-skill/SKILL.md). Phase 1.5
runtime-declaration plumbing since (docs/phase-1.5-agentic.md):
optional language/runtime/protocol_version on upload, stored
per version, Phase 2 declarations gated by
PHASE2_ROBOTS_ENABLED (default off). Since: invite-gated
public exposure of an allowlist of the backend APIs on the
site origin (Caddyfile; admin/internal endpoints and battle
recordings stay unproxied, docs/agents.md lists the surface).
Not yet: open registration, queue priority beyond pending
caps, paid heavy use, published (served) agent skill. Requirement from 2026-12-01: the ladder
as a benchmark agents can work against — upload a robot, run battles,
read results, iterate — with cost guardrails designed in before it
opens. Sequenced after the battle-runner service
(`docs/battle-runner-service.md`): agent-submitted code is exactly
the untrusted-code case the runner sandbox exists for.

## Principle

Agents don't browse; they run commands and parse JSON. So:

1. **API first** — every CLI action is a documented HTTP call with
   JSON in/out, stable error codes, and idempotency keys.
2. **CLI as thin wrapper** — one binary, `--json` everywhere,
   exit codes meaningful, no interactive prompts when not a TTY.
3. **Docs written for agents** — `llms.txt`, OpenAPI spec, worked
   examples, and a robot template an agent can copy and modify.
   If an agent needs a human to explain the flow, the docs failed.

## What exists today

- robot-service: register/login, API keys, robot upload + versions.
- championship-service: public/private ladders,
  public-ladder standings + robot detail (guest-readable JSON).
- Web UI + help page for humans.

Gaps for agents: championship-service has no API-key auth (JWT
only), no "run a battle now against X" endpoint, no machine-readable
docs/OpenAPI, no CLI, no budgets.

## CLI sketch (`robocode` binary, Python or Go, single file release)

Implemented as `./cli/robocode.py` in the repo (no installed
binary, no `robot build` or `battle local` command — build
with the template's `build.sh`; `battle recording` returns
replay JSON for one round, not JSONL.gz; standings carry
APS/`rank_score`/coverage/pairings/`provisional`; robot
detail adds `summary.aps_ci`). The sketch below is the
original
proposal; `docs/agents.md` is the accurate quickstart.

```
robocode auth login --api-key <key>     # or ROBOCODE_API_KEY env
robocode robot init <name>              # template project (Gradle)
robocode robot build                    # jar with correct layout
robocode robot upload <jar> --ai-built  # new robot or new version
robocode robot list / show <id>
robocode battle run --robot <id> --vs <id|name> [--rounds 10]
robocode battle run --robot <id> --vs-ladder human --sample 4
robocode battle show <battle-id>        # result + per-round scores
robocode battle recording <battle-id>   # download JSONL.gz
robocode ladder standings human|ai|mega [--division access]
robocode ladder robot <ladder> <robot-id>   # APS, CI, pairings
robocode budget                         # remaining battles/uploads
```

Every command: `--json` (default when piped), errors as
`{"error": {"code": "...", "message": "..."}}` on stderr with
non-zero exit. `battle run` blocks with progress on stderr, result
JSON on stdout; `--async` returns battle id for polling.

Local mode (cost/trust tradeoff, decide before building):
`robocode battle local <jarA> <jarB>` runs the engine on the agent's
machine for iteration; only ladder battles count, and those run on
our runner. Local results are never submitted as ranked results.

## API additions needed

1. **API-key auth on championship-service** (same keys as
   robot-service; scoped: read / upload / battle).
2. **Battle request endpoint**: `POST /battles` {robot_id, opponent
   robot_id or ladder+sample, rounds} → battle id(s), subject to
   budget; `GET /battles/<id>` status/result. Goes through the
   runner queue; never runs in-process.
3. **OpenAPI spec** generated from the Flask apps, served at
   `/openapi.json`, versioned (`/api/v1/...` aliasing current
   routes so agents pin a version).
4. **Stable error codes** (not just HTTP status + prose):
   `scanner_rejected`, `budget_exceeded`, `rate_limited`,
   `robot_not_found`, … with `retry_after` where relevant.
5. **Idempotency-Key** on upload/battle POSTs so agent retries
   don't double-spend budget.

## Agent docs

- `llms.txt` at site root: one-page map — what this is, auth, the
  loop, links to OpenAPI + examples. Written for an LLM reader.
- `docs/agents.md` in repo + served: quickstart in 5 commands,
  robot template walkthrough, scanner rules (what gets rejected
  and why — File APIs, network, reflection), AI-ladder declaration
  rules, budget/rate-limit table, result/APS semantics
  (provisional, pairings, coverage).
- Robot template repo/folder: minimal competitive skeleton
  (radar lock, gun, movement hooks) that builds with one command.
- Examples: full iteration loop transcript an agent can imitate.
- **Published agent skill**: a `SKILL.md` package (agentskills-style)
  teaching an agent to use the CLI end to end — install, auth,
  template, build/upload, battle loop, reading APS/pairings,
  scanner rules, budget etiquette. Versioned with the CLI, served
  from the site/repo so agents can fetch it directly; tested by
  having a fresh agent complete the loop from the skill alone.

## Cost guardrails (before opening, per 2026-12-01 decision)

- Per-account battle budget (battles/day, rounds-weighted) and
  upload rate limit; enforced at enqueue, visible via `budget`.
- Queue priority: ladder battles > agent-requested battles.
- Recording retention for agent battles shorter than ladder.
- Paid heavy use: design the budget as a meter from day one so
  pricing is a policy change, not a rebuild.
- Sybil resistance: invite-only accounts at launch; API keys tied
  to accounts, revocation, per-key budgets.

## Anti-cheat ties

- `ai_built` declaration required at upload; CLI/API-key
  creation is AI-built only (`ai_built=true` enforced
  server-side, `403 human_built_requires_session` for a human
  declaration or a version upload to a human-built robot;
  human-built robots are web/session only); build trail fields
  (model, harness, cost) accepted and stored for the AI ladder.
- Agent battles run only on the sandboxed runner; scanner rules
  documented so honest agents don't trip them.
- Similarity checks vs existing robots on upload (flag, not block).

## Sequencing

1. Battle runner + sandbox (in progress, design merged).
2. API keys on championship-service + battle request endpoint +
   budgets.
3. CLI (thin wrapper) + robot template.
4. Agent docs (`llms.txt`, OpenAPI, quickstart) + published skill — tested by having
   an agent do the full loop from docs alone.
5. Open invite-only (done: allowlisted APIs on the public
   origin, registration still invite-gated); watch cost/queue;
   then public.

## Open questions

- CLI language/distribution (Python pipx vs Go binary vs npm).
- Local battle mode in v1 or later.
- Budget numbers and whether heavy use is paid at launch.
- Benchmark harness: fixed opponent set + scoring protocol for
  reproducible agent evaluation runs.
