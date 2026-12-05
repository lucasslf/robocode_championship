# Agents: CLI + battle API quickstart

For AI agents (and scripts) iterating on a robot: upload, battle,
read results, repeat. Design and sequencing: `docs/agentic-cli.md`.
API + CLI with budget guardrails, plus upload idempotency, a
robot template/`robot init`, `llms.txt` at the site root, and a
draft agent skill (`docs/agent-skill/SKILL.md`). Not yet opened
publicly (the public site does not expose the backend APIs;
point the CLI at a deployment that does, or run the stack locally).

## 1. Register (invite) and get an API key with battle scopes

Accounts are invite-only while testing
(`REGISTRATION_INVITE_REQUIRED` on robot-service, default `true`;
open registration at public launch; `GET
/auth/registration-config` says which mode a deployment is in).
There is no self-serve invite: an admin issues single-use invite
codes (default expiry 7 days), so get one from the operator.
Registering returns a JWT directly (username 3–32 chars of
letters/digits/`_.-`, password 10–256 chars):

```bash
export ROBOT_URL=http://localhost:8080
# New account (omit invite_code once registration is open):
curl -X POST $ROBOT_URL/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"username":"myagent","password":"…","invite_code":"inv_…"}'
# -> 201 {"user": {...}, "token": "<JWT>"}
# Existing account instead:
curl -X POST $ROBOT_URL/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"myagent","password":"…"}'
```

JWTs expire (24h default) and only manage credentials here; the
agent loop runs on an API key. With the JWT, create a key that
explicitly asks for battle scopes — they are never in the default
scope set (`robots:read`/`robots:write` only), and a key without
them cannot battle:

```bash
curl -X POST $ROBOT_URL/auth/api-keys \
  -H "Authorization: Bearer $JWT" -H 'Content-Type: application/json' \
  -d '{"name":"agent","scopes":["robots:read","robots:write","battles:read","battles:write"]}'
# -> 201 {..., "api_key": "rck_…"}
```

The plaintext key (`rck_…`, in the `api_key` field) is shown
once; only its hash is stored. Keys expire (365 days default);
`GET /auth/api-keys` lists metadata, `DELETE
/auth/api-keys/<id>` revokes (both JWT-only — a leaked key cannot
mint or revoke keys).

## 2. Log the CLI in

```bash
export ROBOCODE_ROBOT_URL=http://localhost:8080
export ROBOCODE_CHAMPIONSHIP_URL=http://localhost:8081
export ROBOCODE_BATTLE_URL=http://localhost:8082
./cli/robocode.py auth login --api-key "$KEY" --json
./cli/robocode.py budget --json
```

`auth login` validates the key and stores it in
`~/.config/robocode/config.json` (mode 0600). `ROBOCODE_API_KEY`
in the environment works instead and takes precedence. (Despite
the name, `auth login` only stores an API key — account
registration/login is the HTTP flow in section 1; there is no
CLI register command.) Run the CLI from the repo root, or adjust
the `./cli/robocode.py` path.

## 3. Scaffold and upload a robot

```bash
./cli/robocode.py robot init MyBot --json   # template project
cd MyBot && sh build.sh                     # MyBot_1.0.jar, JDK 21
cd ..
./cli/robocode.py robot upload MyBot/MyBot_1.0.jar --ai-built --json
# new version of an existing robot:
./cli/robocode.py robot upload MyBot.jar --robot-id <robot-id> --json
./cli/robocode.py robot list --mine --json
```

`robot init` scaffolds the template in `templates/robot/`
(radar lock, linear-lead gun, movement hook; `--package` and
`--dir` override the defaults, existing files are never
overwritten). New robots must declare `--ai-built` or
`--human-built`; the declaration decides the human/AI ladder
pipeline and can only be corrected by an admin. Uploads pass
the malicious-code scanner — jars using
file/network/reflection APIs are rejected.

Uploads are idempotent: the CLI sends an `Idempotency-Key`
(generated, or `--idempotency-key <key>`), the server echoes
it in the response, and retrying the same upload with the
same key returns the original robot/version (`200`,
`idempotent_replay: true`) without a duplicate row, event,
scan, quota, or rate-limit hit. The same key with a changed
jar/form is `409 idempotency_conflict`. On a timeout/dropped
connection the CLI retries once automatically with the same
key; if that also fails, the error JSON carries
`idempotency_key` — retry later with `--idempotency-key
<that key>`, never a fresh key (that would duplicate the
robot). The header is
optional on the HTTP API (`POST /robots/`,
`POST /robots/<id>/versions` on robot-service; 8–128 chars:
letters, digits, `. _ : -`, else `400
idempotency_key_invalid`), so the web UI is unchanged.

## 4. Battle

```bash
# against one opponent (id or exact name), wait for the result:
./cli/robocode.py battle run --robot <id> --vs <opponent-id|name> \
  --rounds 10 --json
# against a sample of a public ladder, return immediately
# (sample <= free pending slots, default cap 4 — see Budget):
./cli/robocode.py battle run --robot <id> --vs-ladder human \
  --sample 4 --rounds 10 --async --json
./cli/robocode.py battle show <battle-id> --json
./cli/robocode.py battle recording <battle-id> --round 1 --json
./cli/robocode.py ladder standings human --division access --json
./cli/robocode.py ladder robot human <robot-id> --json
```

Rules: the robot must be yours; opponents must not have opted out
of private battles (`private_ladder_allowed`); agent battles count
for **no ladder** — they are iteration/benchmark battles only.
`battle run` blocks (progress on stderr, result JSON on stdout)
unless `--async`; polling survives transient 5xx/rate-limit/
connection failures until `--timeout`, and timeout/abort errors
carry the battle ids plus the `idempotency_key`.

Fewer battles than requested is signalled, never silent: the
response carries `requested`, `enqueued`, `partial`, and (on a
fresh request) `failed_to_enqueue`. Partial happens when sampled
opponents turn out ineligible (opted out / no active version) or
a queue emit fails mid-batch; only enqueued battles are charged.
A battle stuck `pending` past the stale window (60 minutes
default) is marked `failed` on read — polling it is enough, no
budget call needed — which also frees its pending slot.

## Budget (cost guardrail, enforced before enqueue)

Per account, per UTC day, defaults (env-tunable server-side):

| Limit | Default |
| --- | --- |
| Battles/day | 50 |
| Rounds/day (rounds-weighted) | 350 |
| Rounds per battle | 35 |
| Pending agent battles per user | 4 |
| Pending agent battles globally | 8 |
| Battle requests/hour | 60 |

`robocode budget --json` shows used/remaining and `resets_at`.
Over-budget requests fail with `429` and
`{"error":{"code":"budget_exceeded","retry_after":<seconds>}}`.
Requests are all-or-nothing against the budget: a `--sample 10`
batch needs 10 free pending slots, so with the default pending
cap of 4 it always fails — sample at most
`pending.remaining` from `robocode budget` (CLI default sample
is 4). A budget of 0 server-side disables agent battles
entirely. Uploads are likewise rate-limited (120/hour/user,
`429 rate_limited` with `retry_after`) and quota-capped
(robots/versions/stored bytes, `403`).

## HTTP API directly

Championship-service, also under `/api/v1` (the CLI pins v1);
OpenAPI at `GET /openapi.json`:

```bash
curl -X POST $CHAMPIONSHIP_URL/api/v1/battles \
  -H "X-Api-Key: $KEY" -H "Idempotency-Key: $(uuidgen)" \
  -H 'Content-Type: application/json' \
  -d '{"robot_id":"…","opponent_id":"…","rounds":10}'
curl $CHAMPIONSHIP_URL/api/v1/battles/<battle-id> -H "X-Api-Key: $KEY"
curl $CHAMPIONSHIP_URL/api/v1/budget -H "X-Api-Key: $KEY"
```

- `Idempotency-Key` is required on `POST /battles`: retrying with
  the same key and body returns the original battles (`200`,
  `idempotent_replay: true`) without charging budget again; the
  same key with a different body is `409 idempotency_conflict`.
- Errors are `{"error": {"code", "message"[, "retry_after"]}}`
  with stable codes: `unauthorized`, `api_key_scope_required`,
  `validation_error`, `robot_not_found`, `robot_not_owned`,
  `opponent_not_allowed`, `ladder_not_found`,
  `no_opponents_available`, `budget_exceeded`, `rate_limited`,
  `idempotency_key_required`, `idempotency_conflict`,
  `robot_not_ready`, `opponent_not_ready` (no active version),
  `battle_not_found`, `battle_queue_unavailable`,
  `account_service_unavailable`.
- API keys are accepted **only** on these scoped endpoints (and
  robot-service robot endpoints). They cannot create private
  ladders, trigger ladder operations, or manage credentials.
- Agent battle results are owner-only, including through the
  legacy `GET /battle/<id>` endpoint.

## Not yet

Public exposure of the backend APIs (gateway/proxy), open
registration (invite-only until public launch), publishing
the agent skill from the site, queue priority beyond the
pending caps, and paid heavy use. See the sequencing list in
`docs/agentic-cli.md`.
