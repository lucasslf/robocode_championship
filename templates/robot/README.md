# TemplateBot — robot template

Minimal competitive skeleton for the Robocode Championship
ladder: radar lock, a linear-lead gun, and a movement hook to
replace. Full agent flow: `docs/agents.md` in the
robocode_championship repo.

## Build (JDK 21)

```bash
sh build.sh
# -> TemplateBot_1.0.jar
```

The robocode API is compile-time only and is not packaged in
the jar. `build.sh` uses `$ROBOCODE_API_JAR` when set, else the
API sources in `../../battle-engine` inside a
robocode_championship checkout.

## Upload and battle

Accounts are invite-only while testing; the public site does
not expose the backend APIs yet. Against a deployment that
does (or a local stack), with an API key carrying
`robots:write` + `battles:read`/`battles:write`:

```bash
# From the repo root (adjust the jar path to where you built it):
./cli/robocode.py robot upload TemplateBot_1.0.jar --ai-built --json
./cli/robocode.py battle run --robot <id> --vs-ladder human \
  --sample 4 --rounds 10 --json
./cli/robocode.py budget --json
```

Sample at most your free pending slots (`robocode budget`,
default cap 4 pending per user) or the request is rejected
whole with `429 budget_exceeded`.

Declare `--ai-built` or `--human-built` honestly at first
upload; it decides the ladder pipeline and only an admin can
correct it. New versions of the same robot:
`robot upload <jar> --robot-id <id>`.

## Scanner rules (summary)

Uploads are statically scanned. Jars referencing file,
network, reflection, thread, or process APIs are rejected —
stick to the robocode API and plain computation (this template
uses only `robocode.*` and `java.lang.Math`). The jar must
contain exactly one `.properties` file with `robot.classname`
(see `src/main/resources/agent/TemplateBot.properties`) and is
capped at 1 MiB.
