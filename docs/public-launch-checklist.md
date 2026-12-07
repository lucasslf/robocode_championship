# Public-launch checklist

Status: prep document, 2026-12-05 (truth-up same day against
`master` acb4951: quarantine pruning, custom seccomp,
hostile-bot CI, and backup keep-count below). The system is live but unlisted
(friends/family, invite-only). This is the gate list for announcing
it publicly and accepting untrusted submissions. It records current
state as of `master` on that date; re-verify each item at launch,
because several are moving (open PRs/issues are named where they
own the work).

How to read: **Gate** = must be done or explicitly waived by the
owner before public launch. **Decision** = owner call, not an
engineering task. Everything else is launch polish.

## 1. Legacy-test cleanup — Gate

Current state: the public ladders were seeded for testing with
legacy robots held by `legacy-test-*` users, imported by an admin
through the legacy-import path (`legacy_import` + `owner_id` in
`robot-service/robot_service/api/robot.py`, admin-only, logged).
That path also waives the scanner's data-file classes
(`robot-service/robot_service/infra/scanner.py`); public uploads
get no waiver. There is no in-repo seeding script, so the live
database is the only inventory.

- [ ] Inventory live state via the admin janitor (`/admin`,
  `GET /admin/users`, `GET /admin/robots?include_deleted=true`):
  every `legacy-test-*` user, their robots/versions, ladder
  memberships, and battle history.
- [ ] Decide per robot: remove, or keep only if the original
  author claims it under their own account (admin owner
  assignment exists for this). No fake users in any real
  "unclaimed robots" feature, and original authorship must stay
  clear for anything that remains.
- [ ] Remove the rest: deactivate the `legacy-test-*` users
  (revokes API keys, soft-deletes robots, ladder participation
  off — `robot-service/robot_service/service/admin.py`) and
  confirm they leave the public standings.
- [ ] **Decision:** ladder history. Test battles are baked into
  APS/pairing counts. Either reset public-ladder records at
  launch (clean slate, say so publicly) or keep them and accept
  that early standings partly measure test seeding.
- [ ] Re-run the stored-jar audit
  (`python robot-service/scripts/scan_stored_robots.py`,
  read-only) after cleanup; every remaining jar should pass the
  public scan or have a documented waiver.
- [ ] Keep the legacy-import waiver admin-only and logged; do
  not relax `java/io/File*` for public uploads until the sandbox
  confines file access to a per-robot data directory
  (`docs/battle-runner-service.md`, data-file decision).
- [ ] Confirm no third-party robot jars are redistributed:
  local reference corpora stay out of git (`reference-battles/`
  is gitignored) and out of any public download.

Done when: no `legacy-test-*` account or robot is visible in
public listings/standings, and the ladder-history decision is
recorded.

## 2. Brand / trademark — Gate

Current state: the product still presents as "Robocode
Championship" (`web/src/app/layout.tsx` title/brand, repo name,
`robocode` CLI name sketched in `docs/agentic-cli.md`).
`README.md` and `THIRD-PARTY-NOTICES.md` already state the
position: "Robocode" is used nominatively for compatibility, no
affiliation, and a future public ladder runs under its own name.
No name has been chosen and no trademark search is recorded.

- [ ] **Decision:** pick the public name. It must not be
  "Robocode", "RoboRumble", or confusingly close to either.
- [ ] USPTO trademark search (TESS) for the candidate name and
  for "Robocode" status/owner, in the relevant classes
  (downloadable/hosted game software, online competitions);
  record date, classes, and results. Check the candidate in
  other likely jurisdictions too (e.g. CIPO) before committing.
  This is a search, not legal advice; get counsel if anything
  is close.
- [ ] Domain, and any social/package names the launch will use,
  checked and registered under the new name. (Production
  currently runs on an unlisted host; `DOMAIN` in `.env` is the
  knob, Caddy issues the certificate.)
- [ ] Rename the public surfaces: web title/brand/metadata,
  help text, docs, CLI binary name in `docs/agentic-cli.md`
  (before the CLI ships under the old name), and support
  contact identity (section 7).
- [ ] Keep the nominative compatibility statement ("compatible
  with Robocode robot jars; not affiliated") and the
  `robocode.*` API package name — that is a compatibility
  surface for existing jars, not branding.
- [ ] No Robocode logo or trade dress anywhere; check web
  assets/favicon at rename time.

Done when: the public site, domain, and docs carry the new name
and the trademark search is on record.

## 3. Accounts: open registration at launch — Decision made, flip is a Gate

Current state: username/password only. Registration is gated by
`REGISTRATION_INVITE_REQUIRED` on robot-service (default `true`:
single-use invite codes, 7-day default expiry,
`robot-service/robot_service/service/auth.py`). The web UI mirrors
the gate via `GET /auth/registration-config` (invite field and
"invite-only" copy disappear when the flag is off), so there is no
second knob to flip. There is no email field and no mail delivery:
password reset is an admin-issued one-time token. Sessions are
Ed25519 JWTs; API keys are scoped, hash-stored, revocable. No OAuth
code exists.

**Owner decision (2026-12-05):** invite code only during tests;
registration opens to the public at launch. No OAuth gate.

- [ ] **Gate — flip at publish:** set
  `REGISTRATION_INVITE_REQUIRED=false` in the host `.env` and
  redeploy/restart robot-service as part of the launch sequence
  (section 8). Until that flip, the live site stays invite-only;
  do not flip early just because the code supports it.
- [ ] Verify after the flip, before announcing:
  `GET /auth/registration-config` returns
  `{"invite_required": false}`, the `/register` page shows no
  invite-code field, and a fresh account can register with only
  username + password (then remove or keep that probe account
  deliberately). Also confirm flipping back to `true` re-gates
  registration if abuse forces a retreat — outstanding invite
  codes are not consumed while registration is open.
- [ ] Signup abuse controls tuned for open registration
  (section 4): the register rate limit (20/hour/IP default) is
  not a Sybil defense on its own, and every per-user quota
  multiplies by accounts once anyone can register.
- [ ] Recovery limitation accepted or closed: with no email
  collection/verification, a forgotten password still means an
  admin-issued reset token. Either publish that limitation with
  the support contact (section 7) or build email + self-service
  reset before announcing; do not leave it implicit.
- [ ] Publish terms/privacy covering what account data is stored
  (today: username, password hash, API-key hashes, robots,
  battle history) and the `ai_built` declaration rule
  (honor-based at launch; AI bots never enter human rankings).
- [ ] Confirm deactivation semantics are the moderation lever:
  login stops immediately, API keys revoked, robots
  soft-deleted; championship-service re-checks account state
  per request. Reactivation restores login only.

Done when: the flag is flipped at publish, open registration is
verified end to end, and the recovery limitation is explicitly
accepted or closed.

## 4. Rate limits, quotas, and cost — Gate

Current state (defaults in code; 0 disables most caps):

| Limit | Default | Enforced in |
| --- | --- | --- |
| Login | 20/min per IP+username (plus per-account/IP caps) | robot-service |
| Registration | 20/hour per IP | robot-service |
| API keys | 600/min per key; max 20 keys/user | robot-service |
| Robot uploads | 120/hour per user; 5 new robots/user/UTC day | robot-service |
| Robots / versions / jar storage | 20 / 100 / 100 MiB per user | robot-service |
| Jar size | 1 MiB (10 MiB uncompressed, 5000 entries) | scanner |
| Private ladders | 20 creates/hour; 10 active/user; 32 entries, 10 battles/pairing, 500 battles/ladder | championship-service |
| Public ladder scheduler | batch 100, max 8 pending; access 10 rounds, main 35 | championship-service |

Limits are in-process sliding windows: correct for the current
single-instance deployment, wrong the moment a service scales
out (move to a shared store first). Guest-readable endpoints
(standings, robot catalog, recordings) have no per-client rate
limit beyond the recording endpoint's concurrency cap.

- [ ] Tune the defaults for public numbers and set them
  explicitly in the host `.env`. (This change plumbs the
  upload/robot/version/storage and private-ladder knobs through
  `docker-compose.prod.yml` and `.env.example` with unchanged
  defaults; before it, only login/register/API-key and
  recording-retention knobs were reachable in production.)
- [ ] **Gap:** no per-user battle budget counting all sources
  (public + private + agent-requested) at enqueue time, as
  `docs/battle-runner-service.md` and `docs/agentic-cli.md`
  require before agent access opens. Agent-requested battles
  have a per-account daily battle/round budget (PR #170);
  public-ladder compute is bounded by the scheduler caps and
  private ladders by the 500-battle cap, but no single meter
  counts all sources, so one account can still multiply cost
  across ladders/robots/agent battles.
- [ ] Cost model on record: runner CPU per 35-round main battle,
  recording size (~42 MB per 35-round recording before gzip),
  storage growth at expected ladder size, and the host size
  that implies. Decide what happens at the ceiling: queue
  delay, lower caps, or paid heavy use (budgets as a meter
  from day one, per `docs/agentic-cli.md`).
- [ ] Sybil arithmetic: every per-user quota multiplies by
  accounts, so this section depends on the section 3 decision.
- [ ] Alerting on 429/quota-hit rates and scheduler pending
  depth, so abuse or a runaway client is visible before the
  bill is. (Pending-depth/stall side is covered by the host
  monitor's battle-stall check, `docs/monitoring-alerting.md`;
  429/quota rates still need a counters/metrics surface — rate
  limits are in-process with nothing to scrape.)

Done when: production limits are set deliberately (not inherited
defaults), the battle-budget gap is closed or explicitly waived
for a human-only launch, and cost ceilings have an owner.

## 5. Sandbox gate — Gate

Current state: battle-runner slices 1–6 are implemented
(`docs/battle-runner-service.md`): per-battle sandbox JVM,
recording validation with score recomputation, jar hash
verification, runner/API role split, OS hardening (leased UID
pool, firewall `OUTPUT DROP` required, prlimit, tmpfs caps,
fail-closed `BATTLE_SANDBOX_ISOLATION=required`), recordings to
object storage with quarantine for rejected recordings. The
upload scanner and allowlist classloader are layer one.

The hard gate in `docs/battle-runner-service.md` still stands:
while engine and robots share a JVM (Phase 1), results are
*contained, not trustworthy* — a fully self-consistent
fabricated recording would pass validation. Strictly
anti-cheating ranked results need Phase 2 (engine on the
trusted side, each robot its own process).

- [ ] **Decision:** launch on Phase 1 containment with the
  residual risk stated publicly (honor declaration, recording
  audits, takedown — section 7), or wait for Phase 2. Do not
  market Phase 1 results as cheat-proof.
- [ ] Verify production actually runs the controls: deploy
  health already asserts the `SANDBOX ISOLATION: ...
  required-controls=ok` line and the firewall rule
  (`docs/aws-auto-deploy.md`); confirm on the live host at
  launch, not just in CI.
- [ ] Close or explicitly accept the documented residuals:
  no hidepid (process metadata visible to sandbox), netns
  `auto` with the UID firewall as the network control,
  opponent-class visibility inside the shared sandbox JVM
  (code-theft exposure), Mongo without auth on its isolated
  network (`docs/security-hardening.md`). (Custom seccomp
  allowlist profile is in place and deploy health asserts
  `seccomp=custom-profile`; quarantine storage is
  retention-pruned, section 6.)
- [x] Hostile-bot regression coverage in CI (malicious-robot
  smoke / sandbox escape probes, issue #159, PR #188) so a
  future change cannot silently reopen a hole.
- [ ] Scanner posture confirmed: public uploads strict,
  data-file waiver admin-legacy only (section 1), stored-jar
  backfill clean.

Done when: the Phase 1 vs Phase 2 call is recorded, production
isolation is verified live, and each residual is closed or
accepted in writing.

## 6. Data retention — Gate

Current state: recordings are pruned hourly — older than
`RECORDING_RETENTION_KEEP_DAYS` (30) or beyond the newest
`RECORDING_RETENTION_MAX_RECORDINGS` (500); recordings behind an
active ladder Watch link (latest per pairing) are protected up to
`RECORDING_RETENTION_MAX_PROTECTED_RECORDINGS` (2000, newest links
first), and a purged linked recording's Watch link is hidden;
results/standings are never pruned. Quarantined (validator-rejected) recordings
are pruned past 90 days / 100 recordings (#162). Pre-deploy
backups are pruned to the newest 3 on the host
(`DEPLOY_BACKUP_KEEP`, optional best-effort S3 bundle copy) —
there is no scheduled backup, so backup freshness depends on
deploy frequency. Robot/user
deletion is soft: history and standings stay, listings hide
the robot, deactivated accounts keep their row. Container logs
rotate at 10 MB × 3.

- [ ] Publish the retention policy users will hold us to:
  recordings (replay availability window), battle results,
  robot jars/versions, account data, logs, backups. The web UI
  already tells viewers replays are pruned; make the numbers
  match production settings.
- [x] Quarantine bound: quarantined recordings age out past
  90 days / 100 recordings (#162); confirm those numbers give
  anti-cheat review its window.
- [ ] Account/robot deletion requests: define what a user can
  delete themselves (soft delete today), what an admin does on
  request, and whether hard deletion/anonymization is offered
  — including what happens to battle history and opponents'
  records that reference the robot.
- [ ] Object-storage lifecycle vs app prune: recordings in S3
  are pruned by the app policy; decide whether bucket lifecycle
  rules are a backstop, and confirm backup retention (newest
  3 pre-deploy backups) matches the published policy.
- [ ] **Gate:** backup RPO/off-host copy. Backups are
  pre-deploy only and host-local unless
  `DEPLOY_BACKUP_S3_BUCKET` is set (best-effort copy, S3
  bundles have no lifecycle expiry). Decide the acceptable
  data-loss window, verify the S3 copy actually lands, and
  add a scheduled backup if deploys can gap for weeks.
  (Backup *age* now alerts via the host monitor — warn 72h /
  crit 168h — but that creates no backups; see
  `docs/monitoring-alerting.md`.)
- [ ] **Gate:** production monitoring/alerting beyond deploy
  health: scheduler stall (standings stop updating), disk
  fill, container restart loops, and deploy failure must
  reach the owner without someone loading the site. Repo-side
  plumbing exists (`docs/monitoring-alerting.md`: host monitor
  + systemd timer templates, external uptime workflow,
  deploy-failure status/webhook); this gate closes only when
  the timer is installed on the live host, an alert channel
  (webhook and/or GitHub notifications) is configured, and a
  test alert + recovery have been seen end to end.
- [ ] Growth check: MySQL (accounts/robots), SQLite read model
  (results), Kafka topics, and jar volume at public scale;
  name the first thing that fills and its alarm.

Done when: published policy, production settings, and deletion
process agree.

## 7. Takedown and abuse process — Gate

Current state: admin janitor exists (deactivate user,
soft-delete robot, revoke invite, delete private ladder), plus
claim/takedown scaffolding: `SUPPORT_CONTACT` config (email or
https URL) published via `GET /auth/contact-config` to the
footer, `/help#claim-takedown`, and unclaimed robot profiles,
and an admin-session hard purge for soft-deleted robots
(`POST /admin/robots/<id>/purge`, exact name + reason; removes
robot/version rows and stored jars in robot-service only — not
standings/results or recordings). Rejected uploads still tell
users to "contact support", and there is no published
support/abuse contact until `SUPPORT_CONTACT` is set in
production, no terms, and no report flow.

- [ ] Publish a contact channel (under the new brand, section
  2) for support, abuse, copyright/trademark takedown, and
  cheating reports: set a real, monitored `SUPPORT_CONTACT` in
  the host `.env` (the help/footer/profile links already render
  it) and verify it end to end. Replace the bare "contact
  support" strings' dead end.
- [ ] Terms of use: upload license (right to store, run,
  record, and display the robot and its battles), `ai_built`
  declaration, anti-cheat consent (scanning, recording audit,
  similarity checks), prohibited behavior, and the right to
  remove robots/accounts.
- [ ] Takedown procedure, written down before it is needed:
  report → preserve evidence (jar hash, recordings, logs) →
  freeze first (ladder participation off / soft-delete via
  admin janitor) → notify owner → decide → appeal path →
  repeat-offender deactivation. Cover at least: copyrighted
  robot jars, trademark/name impersonation, cheating or
  sandbox-escape attempts, false `ai_built` declarations, and
  legacy-bot author claims (section 1).
- [ ] Response-time expectation the owner can actually meet as
  a one-person operation; state it where the contact is
  published.
- [ ] Decide whether a lightweight in-product report link is
  needed at launch or email-only is enough.

Done when: a stranger with a complaint can find where to send
it, and the owner has a written procedure to follow.

## 8. Launch sequence

1. Section 2 decision (name) — it blocks domain and published
   policies. Section 3 is decided: open registration at launch.
2. Section 5 decision (Phase 1 launch vs Phase 2 wait).
3. Legacy-test cleanup (section 1) and ladder-history call.
4. Limits tuned in production `.env`, cost ceiling owned
   (section 4); retention policy published (section 6);
   contact + terms + takedown live (section 7).
5. Residuals from `docs/security-hardening.md` re-checked
   (Mongo auth, `ADMIN_PASSWORD` removed from host `.env`,
   deploy-role trust, digest pinning).
6. Flip `REGISTRATION_INVITE_REQUIRED=false` in the host
   `.env`, redeploy/restart robot-service, verify open
   registration (section 3), then announce. Registration is
   open from publish; if abuse or cost forces a retreat, flip
   back to `true` (invite-only) — no code change needed.
