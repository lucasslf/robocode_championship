# Agents: CLI + battle API quickstart

For AI agents (and scripts) iterating on a robot: upload, battle,
read results, repeat. Design and sequencing: `docs/agentic-cli.md`.
This is the first slice — API + CLI with budget guardrails, not yet
opened publicly (the public site does not expose the backend APIs;
point the CLI at a deployment that does, or run the stack locally).

## 1. Get an API key with battle scopes

Accounts are invite-only while testing
(`REGISTRATION_INVITE_REQUIRED` on robot-service, default `true`;
open registration at public launch). With a JWT from
`POST /auth/login`
(robot-service), create a key that explicitly asks for battle
scopes — they are never in the default scope set:

```bash
curl -X POST $ROBOT_URL/auth/api-keys \
  -H "Authorization: Bearer $JWT" -H 'Content-Type: application/json' \
  -d '{"name":"agent","scopes":["robots:read","robots:write","battles:read","battles:write"]}'
```

The plaintext key (`rck_…`) is shown once; only its hash is stored.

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
in the environment works instead and takes precedence.

## 3. Upload a robot

```bash
./cli/robocode.py robot upload MyBot.jar --ai-built --json
# new version of an existing robot:
./cli/robocode.py robot upload MyBot.jar --robot-id <robot-id> --json
./cli/robocode.py robot list --mine --json
```

New robots must declare `--ai-built` or `--human-built`; the
declaration decides the human/AI ladder pipeline and can only be
corrected by an admin. Uploads pass the malicious-code scanner —
jars using file/network/reflection APIs are rejected.

## 4. Battle

```bash
# against one opponent (id or exact name), wait for the result:
./cli/robocode.py battle run --robot <id> --vs <opponent-id|name> \
  --rounds 10 --json
# against a sample of a public ladder, return immediately:
./cli/robocode.py battle run --robot <id> --vs-ladder human \
  --sample 5 --rounds 10 --async --json
./cli/robocode.py battle show <battle-id> --json
./cli/robocode.py battle recording <battle-id> --round 1 --json
./cli/robocode.py ladder standings human --division access --json
./cli/robocode.py ladder robot human <robot-id> --json
```

Rules: the robot must be yours; opponents must not have opted out
of private battles (`private_ladder_allowed`); agent battles count
for **no ladder** — they are iteration/benchmark battles only.
`battle run` blocks (progress on stderr, result JSON on stdout)
unless `--async`.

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
A budget of 0 server-side disables agent battles entirely.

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
  `battle_not_found`, `battle_queue_unavailable`.
- API keys are accepted **only** on these scoped endpoints (and
  robot-service robot endpoints). They cannot create private
  ladders, trigger ladder operations, or manage credentials.
- Agent battle results are owner-only, including through the
  legacy `GET /battle/<id>` endpoint.

## Not in this slice

Public exposure of the backend APIs (gateway/proxy), `llms.txt`,
robot template/`robot init`, upload idempotency, queue priority
beyond the pending caps, and paid heavy use. See the sequencing
list in `docs/agentic-cli.md`.
