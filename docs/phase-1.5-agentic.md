# Phase 1.5 — agentic flow before Phase 2

Status: implemented plumbing, 2026-12-05. Phase 1.5 is the
agentic layer on top of the Phase 1 ladder (Java jars, shared-JVM
battles in the sandboxed runner), sequenced **before** Phase 2
(out-of-process, language-agnostic robots,
`docs/phase2-design.md`) so agents can already upload, battle,
read results, and iterate — and so Phase 2 later adds runtimes
behind an unchanged CLI/API shape instead of redesigning it.

Design detail: `docs/agentic-cli.md`. Agent quickstart:
`docs/agents.md`. This document is the phase plan and its exit
criteria.

## Scope (what Phase 1.5 is)

1. **API first, CLI as thin wrapper** (`cli/robocode.py`):
   API-key auth with explicit scopes, battle request + budget
   endpoints under `/api/v1`, OpenAPI, stable error codes,
   `Idempotency-Key` on battle and upload POSTs, `--json`
   everywhere, meaningful exit codes.
2. **Cost guardrails before opening**: per-account daily
   battle/round budgets, pending caps, upload rate limits and
   quotas, all enforced before enqueue and visible via
   `robocode budget`.
3. **Agent-readable docs**: `llms.txt`, `docs/agents.md`, robot
   template + `robot init`, draft agent skill
   (`docs/agent-skill/SKILL.md`).
4. **Extensible runtime declaration (this slice)**: uploads may
   declare `language`, `runtime`, and `protocol_version`; the
   declaration is stored per robot version, echoed in robot /
   version JSON and in the additive `RobotCreated` event fields,
   and accepted by the CLI as
   `robot upload --language/--runtime/--protocol-version` and
   `robot init --language`. Absent fields mean the Phase 1 robot
   (`java` / `jvm` / no protocol), so every existing client,
   jar, and stored row is unchanged.

## The gate: `PHASE2_ROBOTS_ENABLED` stays off

One kill-switch, default `false`, read by battle-runner (protocol
codec) and now robot-service (upload acceptance); only
`true`/`1`/`yes`/`on` enable it, anything else fails closed.

| Declaration | Gate off (default) | Gate on |
| --- | --- | --- |
| absent, or `java`/`jvm`, no `protocol_version` | accepted (Phase 1) | accepted |
| `java`/`jvm` + `protocol_version=1.0` | `403 phase2_robots_disabled` | accepted, stored as metadata |
| other language (e.g. `python`) | `403 phase2_robots_disabled` | `400 unsupported_robot_language` |
| other runtime | `403 phase2_robots_disabled` | `400 unsupported_robot_runtime` |
| other protocol version | `403 phase2_robots_disabled` | `400 unsupported_protocol_version` |
| malformed value | `400 invalid_robot_runtime` | `400 invalid_robot_runtime` |

Rules that keep this honest:

- **No unrunnable robots.** Even with the gate on, only
  declarations robot-service can actually ingest are accepted
  (today: a Java jar). A `python` declaration is never stored
  against a jar and never enters a ladder.
- **Metadata is not execution.** Storing `protocol_version=1.0`
  on a Java jar does not put it on the per-turn protocol; battles
  run exactly as Phase 1 until the Phase 2 slices wire the
  supervisor/shim path. Nothing may present a Phase 1 result as
  strictly anti-cheating (phase2-design hard gate).
- **The CLI does not hardcode languages.** It forwards the
  declaration and lets the server validate/gate, so adding a
  runtime later needs no CLI flag change. `robot init` is the
  one exception: only a Java template exists, so a non-java
  `--language` fails locally with `unsupported_robot_language`
  instead of scaffolding Java under a false label.
- **Idempotent replay wins over the gate.** Retrying an already
  accepted upload with its `Idempotency-Key` replays the original
  robot/version even if the gate has since closed; the gate
  applies to new declarations, not to history.

## Non-goals

- No Phase 2 execution: no out-of-process robots, no Python (or
  other) artifact format, scanner, SDK, or standings. Those are
  phase2-design slices 2–5.
- No public opening decisions in this phase: open
  registration, queue priority beyond pending caps, and paid
  heavy use stay as listed in `docs/agentic-cli.md`. (Owner
  sign-off since: an allowlist of the agent APIs is exposed on
  the public origin, registration still invite-gated; see
  `docs/agents.md`.)
- No change to physics, scoring, APS, ladders, or the
  `ai_built` declaration rules.

## Exit criteria

Phase 1.5 is done when all of these hold; Phase 2 slices may
then start (behind the same gate, still default off):

- [ ] A fresh agent, given only `llms.txt` / `docs/agents.md` /
      the agent skill, completes the loop unaided: key → init →
      build → upload → battle → read result/APS → budget.
      Attempted 2026-12-06 from the public `llms.txt` only:
      hard-blocked at step 1 — invite-only with no self-serve
      invite, and the backend APIs were not exposed on the
      public origin. The exposure half is now done (owner
      sign-off below; allowlisted APIs live on the public
      origin, registration still invite-gated, unauthenticated
      calls return auth errors, CLI standings/robot list work
      against the origin). This criterion passes once an invite
      is issued to a fresh agent and it completes the loop
      unaided.
- [x] Backwards compatibility proven by tests: uploads without
      the new fields, existing stored versions, and the web UI
      behave exactly as Phase 1 (defaults `java`/`jvm`/null).
      Verified 2026-12-06: runtime-declaration + upload
      idempotency suites pass (35 tests).
- [x] Gate proven by tests: with `PHASE2_ROBOTS_ENABLED` unset
      or invalid, every Phase 2 declaration is rejected with
      `403 phase2_robots_disabled` before scanning/saving, and
      no Phase 2 path is reachable in the runner.
      Verified 2026-12-06 by the same suites plus the prod
      compose render asserting `false` for runner and
      robot-service in CI.
- [x] Stable machine contract: error codes above plus the
      battle-API codes in `docs/agents.md`; idempotent retries
      never double-spend budget, quota, or rate limit.
      Verified 2026-12-06: agent-API suite (27 tests) and CLI
      suite (26 tests) pass, including replay/conflict cases.
- [x] Budgets/quotas enforced before enqueue and observable via
      `robocode budget`; a server-side budget of 0 disables
      agent battles. Verified 2026-12-06 by the agent-API suite
      (budget-exceeded and budget-read cases).
- [x] CI green on the full suite (robot/championship services,
      CLI, battle-service/engine, compose render asserting the
      gate defaults off in prod for runner and robot-service).
      Verified 2026-12-06 on master `264b2f8`, and again for
      the API-exposure merge `601529a` (PR #222): Smoke test,
      CodeQL, and Deploy all success; site and `llms.txt` 200.
- [x] Owner sign-off to flip any public-opening switch
      (registration, API exposure) — separate from this phase;
      Phase 1.5 itself opens nothing. Signed off 2026-12-05
      for invite-gated API exposure only: an allowlist of the
      agent APIs is live on the public origin (PR #222,
      `docs/agents.md` lists exposed/blocked routes);
      registration stays invite-only until the public-launch
      flip.

## What Phase 2 inherits

The declaration fields, error codes, CLI flags, and
`RobotCreated` fields above; phase2-design slice 2 (Java jars
behind the protocol) starts consuming `protocol_version`, and
slice 4 (Python) turns `unsupported_robot_language` into an
accepted artifact format — each slice checking
`PHASE2_ROBOTS_ENABLED` in its own service, per the design's
kill-switch rules.
