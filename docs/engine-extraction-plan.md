# Engine extraction plan

Status: **done 2026-12-06.** Engine extracted with history to
lucasslf/battle-engine, v1.0.0 published as a GitHub Release jar +
SHA-256; this repo pins that exact version via
`scripts/fetch-battle-engine.sh` (checksum-verified) and no longer
contains `battle-engine/`. The plan below is kept as the record of
the boundary and mechanics. Consumption uses pinned GitHub Release
assets rather than Maven Central/GitHub Packages (Packages requires
auth even for public downloads; Central needs namespace setup) —
revisit if external Maven consumers appear.

## Goal

Eventually the engine/core lives in its own open-source repository,
while the ladder (the hosted competition: accounts, rankings,
scheduling, deployment) stays in this repository under the owner's
control. Anyone can then build on, audit, or self-host the engine;
operating the official ladder remains a separate, controlled concern.

## Boundary

The engine is an isolated, standalone component: its own jar, zero
runtime dependencies, and **no cloud, database, or network
dependencies** — no AWS/cloud SDKs, no JDBC or database clients, no
message queues, no HTTP/socket clients, no reading of service
configuration or credentials from the environment. It takes its inputs
(robot jars, battle configuration) from its caller, simulates, and
returns a result plus a recording through caller-supplied
paths/streams. Anything that needs a cloud, a database, or a network
is by definition not engine code.

In particular, the **cloud battle-runner service is not the engine**:
it is ladder infrastructure that *consumes* the engine jar — queueing
battles, fetching jars, sandboxing, storing recordings/results, and
reporting back are runner/ladder concerns. The same applies to
`battle-service` today. Consumers may depend on the engine; the
engine must never depend on a consumer, directly or transitively.

### Moves to the engine repository

- `battle-engine/` — the deterministic battle simulation
  (`lucasslf.battle_engine`: physics, radar, bullets, collisions,
  scoring, recording writer/reader).
- The robot API — the clean-room `robocode.*` base classes and event
  types existing robot jars compile and run against. This is the
  public compatibility surface; it moves with the engine, never
  separately.
- The battle protocol / recording format — the turn-by-turn recording
  schema (today documented in `docs/recording-schema.md`) and, when
  Phase 2 lands, the per-turn out-of-process robot protocol
  (`docs/phase2-design.md`). The format spec and its reference
  reader/writer belong with the engine so third parties can produce
  and verify recordings without the ladder.
- Engine tests and self-tests, plus the engine's own build files
  (`battle-engine/pom.xml`, `build.sh`).
- The future desktop battle viewer/runner (below) — it lives with the
  engine, not the ladder.

### Stays in this (ladder) repository

- `robot-service/`, `championship-service/`, `battle-service/`,
  `web/`, `cli/` — accounts, robot registry/upload and scanning,
  ladder/pairing logic, battle orchestration and sandboxing,
  results/standings, and the agent API/CLI.
- `contracts/` — the inter-service event contracts between ladder
  services (battle-created/finished, robot-created). These are ladder
  internals, not engine protocol.
- Deployment and operations: `docker-compose*.yml`, `Caddyfile`,
  `scripts/`, deploy workflows, and ladder-specific docs
  (`docs/aws-auto-deploy.md`, `docs/public-launch-checklist.md`,
  `docs/unclaimed-legacy.md`, etc.).
- The cloud battle-runner service and `docs/battle-runner-service.md`
  stay here: the runner supervisor, sandbox, queue/object-storage
  plumbing, and result signing are ladder infrastructure that
  *consumes* the engine jar. None of it moves to the engine repo,
  and none of its cloud/db/network dependencies may leak into the
  engine.

Rule of thumb until the split: if a change is about how a battle is
simulated or what a robot can observe/do, it belongs in
`battle-engine/` with no dependency on ladder services; if it is
about who may play, how battles are scheduled/scored into rankings,
or how the site is operated, it stays out of the engine. The engine
keeps its zero-runtime-dependency property — that is what makes the
extraction cheap later.

### Dependency audit (2026-12-05)

Audited `battle-engine/` against the boundary above (build files plus
every import and fully-qualified reference in main and test sources):

- `battle-engine/pom.xml` declares **zero dependencies** — only the
  compiler and jar build plugins. `build.sh` compiles with plain
  `javac --release 21`, no downloads.
- Every import is JDK (`java.*`), the engine's own `robocode.*` API,
  or `lucasslf.battle_engine.*`. No cloud SDK, database/JDBC, queue,
  HTTP-client, or framework imports anywhere; no environment/config
  or credential reads.
- The only `java.net` use is `URL`/`URLClassLoader` in
  `RobotLoader`/`AllowlistClassLoader`, loading a robot jar from a
  local file path supplied by the caller (`jarPath.toUri().toURL()`)
  — classloading, not networking. The allowlist actively denies
  robot code access to `java.net` and friends.
- `java.awt` use is the painting API (`Graphics2D`, `Color`, …) that
  robot jars compile against; `java.io`/`java.nio.file` use is local
  file/stream handling for jars and recordings at caller-supplied
  locations.

**Findings: no violations, nothing to fix.** The engine already
satisfies the standalone-jar boundary; the extraction is a packaging
and repository exercise, not a disentangling one. Re-run this audit
at split time and treat any new non-JDK import in `battle-engine/`
as a boundary breach to reject in review.

## Future desktop battle viewer/runner

Not now — recorded here so it lands on the right side of the boundary
when it is built. The engine repository eventually ships a desktop
battle viewer/runner for local robot testing, replacing the legacy
Robocode desktop app as the way authors develop against the engine:

- Run local battles on your own machine — your robot against sample
  bots bundled with the tool — with no ladder account, upload, or
  network involved.
- Watch battles live and replay recordings, reusing the existing
  visualizer and the recording format/protocol above rather than
  inventing a second rendering or replay path. Anything the ladder
  visualizer can show, the desktop tool shows from the same
  recording; a recording produced locally is the same format the
  ladder produces.
- It lives with the engine because it is an engine-development tool:
  it must track the robot API and simulation behavior exactly, and
  third-party engine users need it without the ladder. The ladder
  only consumes its recordings/results if a future local-testing or
  agentic flow submits them, and then only as untrusted input to be
  validated like any other.

Until the extraction (and this tool) exist, local testing stays as it
is today; building the desktop app is not a prerequisite for the
split, and the split is not a prerequisite for prototyping it in-tree
under `battle-engine/` if that becomes useful earlier.

## History-preserving split

When the time comes, extract with history, not a copy-paste snapshot:

1. Fresh clone of this repository; never rewrite history in the
   ladder repo itself.
2. `git filter-repo` (preferred) to keep only the engine paths
   (`battle-engine/`, the recording-schema/protocol docs) and rename
   them to the new repo root, e.g.
   `git filter-repo --path battle-engine/ --path docs/recording-schema.md --path-rename battle-engine/:`
   — exact path list to be fixed at split time. `git subtree split`
   is the fallback if filter-repo is unavailable; it preserves the
   same commit history for the extracted prefix.
3. Add the new repo's scaffolding in a fresh commit on top:
   `LICENSE`, `THIRD-PARTY-NOTICES.md`, README, CI (below), and a
   note recording the source repo and the commit the extraction was
   taken from.
4. In this repo, a follow-up PR deletes `battle-engine/` and switches
   `battle-service` to the published artifact (below). The ladder
   repo's history is untouched — old commits still show the engine
   in-tree, which is fine and desirable for provenance.
5. Sanity-check the extracted history before publishing: no ladder
   secrets, no third-party robot jars, no local-only material
   (e.g. `reference-battles/`) anywhere in the kept paths or their
   history. If anything unwanted is found in history, stop and clean
   it with filter-repo before the repo goes public — after
   publishing, history rewrites are effectively impossible.

## Versioned artifact consumption

- The engine repo publishes a versioned artifact (Maven jar,
  `lucasslf:battle-engine` today; groupId to be settled at split
  time) to a public registry (Maven Central preferred, GitHub
  Packages as fallback) on tagged releases.
- Semantic versioning, with the robot API and recording/protocol
  format as the compatibility contract: breaking API or format
  changes bump major; simulation-behavior changes that alter battle
  outcomes bump at least minor and are called out in release notes,
  because they change competitive results.
- The ladder pins an exact engine version in `battle-service`'s
  build; upgrading is an explicit PR that bumps the pin and passes
  ladder CI — never a floating/`SNAPSHOT` dependency in production.
  The engine version used for a battle is recorded with its result
  so historical recordings stay interpretable.
- Until the split, the in-tree `1.0-SNAPSHOT` module consumed via the
  local build remains the mechanism; nothing changes now.

## CI on both sides

- Engine repo: build + engine self-tests on every PR and push;
  release workflow on tags that builds, tests, and publishes the
  artifact. Same discipline as here — required checks, owner review
  for merges, read-only default Actions permissions.
- Ladder repo: existing CI unchanged, plus the pinned-artifact
  resolution is exercised by the normal `battle-service` build/test
  jobs, so a bad engine release fails ladder CI before it can deploy.
- Compatibility gate: a new engine release is only adopted by the
  ladder after its CI passes against the new pin; engine CI passing
  alone never auto-deploys anything to the ladder.

## License

Apache-2.0, same as this repository (`LICENSE`). The extracted repo
carries its own copy of `LICENSE` and `THIRD-PARTY-NOTICES.md`,
including the clean-room note: the `robocode.*` API is a
reimplementation (signatures and observed behavior only, no Robocode
source), and "Robocode" is used nominatively for compatibility. The
engine repo gets its own name/branding decision at split time (see
`docs/naming.md`); it does not inherit the ladder's name by default.

## Timing

- **Not now.** No new repository, no code move, no artifact
  publishing until Phase 1 is stable in production and the robot API
  / recording format are frozen enough that external consumers would
  not be churned by weekly breaking changes.
- Revisit when: Phase 1 has run stably for a meaningful period, the
  API surface has stopped changing incompatibly, and (ideally) the
  Phase 2 protocol design is settled, so the protocol can move with
  the engine in the same extraction instead of forcing a second one.
- Until then, the only action is keeping the boundary above clean:
  engine code stays dependency-free and ladder-agnostic, and new
  protocol/format decisions are documented where they can move with
  the engine later.
