# Unclaimed / legacy robots

Status: **prep**. The data model and admin paths below exist so legacy
robots can be represented honestly; this document is the policy and
the gate list that must be satisfied before any legacy robot is
seeded into a public ladder at scale. It is not legal advice.

## Why

A public ladder is only interesting with a real field to fight. The
historical Robocode community produced many well-known robots whose
authors may never register here. Showing those robots is only
acceptable if authorship is never misrepresented and an author who
shows up can claim, correct, or remove their robot.

## Definitions

- **Claimed robot**: `owner_id` names a real, registered account.
  The owner manages versions and settings.
- **Unclaimed robot**: `owner_id` is null. It was imported by an
  admin as a legacy robot; `author_name` records the original
  author. It is admin-managed until claimed.
- **Legacy import**: the admin-only import path
  (`legacy_import=true`) for a historical jar, including its narrow
  scanner waiver for data-file classes. Public uploads never get the
  waiver.

## Invariants

1. **Author always clear.** Every legacy import records
   `author_name` (enforced at import; a robot cannot be unclaimed
   without one). Standings and robot pages display the owner, or
   `author (unclaimed)`, or `owner (originally by author)` after a
   claim. Attribution is admin-managed: owners/claimants cannot
   rewrite or erase it.
2. **No fake users.** Never create a placeholder account
   (`legacy-test-*`, a robot-named user, the importing admin) to
   stand in for an author. Unclaimed means `owner_id = null`.
   Existing test robots parked under `legacy-test-*` users are
   pre-policy scaffolding: convert them (below) or delete them
   before public launch; do not add more.
3. **Jars are not blanket-rehostable.** A legacy jar is stored only
   so battles can run. There is no public download: the web tier
   never links a jar, and in production only Caddy→web is published
   (robot-service, which serves jars to battle-service over the
   internal network, is not public). Do not add a download button,
   a public jar URL, or a bulk export for legacy robots. Internal
   payloads still carry `file_name`/`url` for battle-service; keep
   them off guest-facing surfaces (see roadmap).
4. **Claim, correct, remove.** An author can claim their robot,
   ask for attribution correction, or ask for removal (takedown).
   Removal is not argued with: soft-delete first, ask questions
   later.

## Provenance record (required before import)

`author_name` alone is not provenance. Before importing a legacy
jar, record — in a durable admin-only place, not the public repo —
at least:

- robot name, version, and original author (as credited by the
  author/community, not guessed);
- where the jar came from (source collection/URL, date obtained);
- the basis for hosting it (author permission, license terms that
  allow redistribution/execution, or "unknown — do not seed
  publicly");
- who imported it and when;
- the `ai_built` declaration basis (historical robots are
  human-built; if that is not clear, do not put the robot on the
  human ladder).

If the basis is unknown, the jar stays out of public ladders.
"Everyone used to share these jars" is not a basis. A future slice
should move this record into an admin-only table; until then the
ops record is the gate, and imports without one are out of policy.

## What exists today (this slice)

- `robot.author_name` (+ migration `0002` in robot-service and
  championship-service), serialized as `author_name` and derived
  `unclaimed`; championship sync carries both into standings.
- Admin legacy import **requires** `author_name`. With `owner_id`
  it assigns to that real account; without, the robot is unclaimed
  (previously it silently became the importing admin's robot).
  Ordinary uploads cannot set `author_name` (no spoofed
  attribution).
- Admin-only `PATCH /robots/<id>` with `author_name` (correct
  attribution) and `owner_id` (manual claim: a user id; unclaim:
  `null`, only once `author_name` is recorded). This is the manual
  claim path until self-service claiming exists.
- Removal: admin `DELETE /admin/robots/<id>` (or owner delete)
  soft-deletes, switches ladder participation off, and membership
  sync deactivates the robot. History/recordings remain — see
  takedown limits below.
- Hard purge (robot-service only): admin-session
  `POST /admin/robots/<id>/purge` with the exact robot name
  re-typed (`confirm_robot_name`) and a `reason`. It refuses a
  live robot (409: soft-delete/freeze first), then removes the
  robot row, version rows, and stored jars (a jar still referenced
  by another row is retained), logs the admin/reason, and reports
  counts plus its scope. The admin page exposes it for
  soft-deleted robots. It does **not** purge
  championship-service standings/results or battle-service
  recordings.
- Claim/correction audit: manual claim/unclaim and attribution
  correction via `PATCH /robots/<id>` are logged with the admin,
  old/new author, and old/new owner, until a self-service claim
  flow with its own audit log exists.
- Contact config placeholder: `SUPPORT_CONTACT` (email or https
  URL) on robot-service, published via `GET /auth/contact-config`
  and shown in the footer, on `/help#claim-takedown`, and on
  unclaimed robot profiles. Unset/malformed publishes nothing and
  the UI says the channel is not published yet — never a
  fabricated address.
- Web: standings, robot profile, and ladder robot pages show
  attribution via `web/src/lib/attribution.ts`; standings search
  matches author names. Unclaimed profiles link to the
  claim/correction/removal instructions; there is no self-service
  claim button.

## Claim process (manual, current)

1. Author contacts the operator through the published
   `SUPPORT_CONTACT` channel (setting a real one is a launch gate,
   below; the config/UI scaffolding exists) and registers an
   account.
2. Operator verifies authorship out of band — e.g. control of the
   original community identity/repo/site, or a new jar only the
   author could produce. When in doubt, do not transfer; an
   unclaimed robot harms nobody, a wrongly claimed one does.
3. Admin assigns: `PATCH /robots/<id>` `{"owner_id": "<user id>"}`.
   `author_name` stays, so the robot shows
   `owner (originally by author)` when they differ.
4. The claimant may then upload new versions (normal scanner rules;
   the legacy waiver does not carry over) or ask for removal
   instead.

Self-service claiming (proof-of-authorship challenge, dispute
window, audit log) is a later slice; do not improvise it in the UI
before that design exists.

## Remove / takedown process

1. On an author (or rights-holder) request: admin soft-deletes the
   robot immediately (`DELETE /admin/robots/<id>`), before
   verifying beyond reasonable doubt. It disappears from listings
   and ladder sync deactivates it; no new battles are scheduled.
2. Confirm to the requester what was removed and what remains:
   soft delete keeps the row, stored jar, battle history, and
   recordings. If the requester wants the jar purged, an admin
   runs the hard purge above (`POST /admin/robots/<id>/purge`,
   exact name + reason), which removes the robot/version rows and
   stored jars from robot-service. Battle history, standings, and
   recordings in other services are **not** purged by it; purging
   those (or an explicit operator decision that soft delete +
   robot-service purge + manual follow-through is enough) remains
   a launch gate if legacy robots are seeded publicly.
3. Never re-import a removed robot under a different name/author.

## Converting existing `legacy-test-*` robots

For each test robot that should stay: record provenance, then
`PATCH /robots/<id>` with `{"author_name": "...", "owner_id": null}`
(admin). For the rest, delete the robot. Then deactivate the
`legacy-test-*` users. Verify standings show
`author (unclaimed)`, not a test username.

## Launch gates before seeding legacy robots publicly

- [ ] Provenance record exists for every seeded robot (above).
- [ ] A published contact path for claim/correction/takedown.
      Scaffolding exists (`SUPPORT_CONTACT` → footer/help/profile);
      the gate is setting a real channel in production and
      verifying it is monitored.
- [ ] Hard-purge path for recordings/standings history on
      takedown, or an explicit operator decision that soft delete
      + robot-service hard purge (jars/versions/row, implemented)
      + manual purge of the rest is enough, written down here.
- [ ] Guest-facing payloads/pages audited: no jar `url`/`file_name`
      leaks, no download affordance; `/_uploads/robots/` stays
      internal-only (authenticating it for battle-service is
      defense in depth worth doing).
- [ ] `legacy-test-*` users/robots converted or deleted.
- [ ] Runtime sandboxing posture decided for untrusted historical
      jars (they run in-process today; the legacy scanner waiver
      makes this sharper, not softer).

## Roadmap after prep

1. Admin-only provenance table + import form that requires it.
2. Hard purge of recordings/standings history for takedown
   (robot-service jar/version/row purge is implemented).
3. Self-service claim with verification and audit log.
4. Authenticated internal jar serving; strip `url`/`file_name`
   from guest-readable robot payloads.
5. Author pages, once 1–3 exist. (Unclaimed profiles already link
   to the manual claim/correction/removal instructions.)
