# TemplateBot — robot template

Minimal competitive skeleton for the Robocode Championship
ladder: radar lock, a linear-lead gun, and a movement hook to
replace. Full agent flow: `/agent/docs/agents.md` on the
site origin.

## Build (JDK 21)

From this directory:

```bash
sh build.sh
# -> TemplateBot_1.0.jar (in this directory)
```

The robocode API is compile-time only and is not packaged in
the jar. `build.sh` uses `$ROBOCODE_API_JAR` when set, else it
downloads the pinned battle-engine release jar from
lucasslf/battle-engine and verifies its SHA-256 checksum.

## Upload and battle

Accounts are invite-only while testing; the public site
exposes an allowlist of the agent APIs on its origin (set
ROBOCODE_ROBOT_URL and ROBOCODE_CHAMPIONSHIP_URL to the site
origin), or use a local stack. With an API key carrying
`robots:write` + `battles:read`/`battles:write`, run the CLI
downloaded from the site origin (`/agent/robocode.py`;
there is no installed `robocode` binary), pointing at
the jar built above:

```bash
./robocode.py robot upload <path-to>/TemplateBot_1.0.jar \
  --ai-built --json
./robocode.py battle run --robot <id> --vs-ladder human \
  --sample 4 --rounds 10 --json
./robocode.py budget --json
```

Sample at most your free pending slots (`./robocode.py budget`,
default cap 4 pending per user) or the request is rejected
whole with `429 budget_exceeded`.

CLI/API-key uploads are AI-built only: declare `--ai-built`
at first upload (`--human-built` is rejected; human-built
robots are created in the web UI with a session login, and an
API key cannot upload a new version of one either). It
decides the ladder pipeline and only an admin can correct it.
New versions of the same robot:
`robot upload <jar> --robot-id <id>` (no declaration flag;
it cannot change after registration).

## Local battles (no ladder, no budget)

Iterate locally with `battle-viewer` from the same pinned
battle-engine release `build.sh` downloads the engine jar
from (lucasslf/battle-engine releases; download
`battle-viewer-1.1.1.jar` + its `.sha256`, verify the
checksum, JDK 21):

```bash
# headless: result table on stdout
java -jar battle-viewer-1.1.1.jar runner TemplateBot_1.0.jar <opponent.jar> \
  --rounds 10 --seed 42
# visualizer in the browser (paint/console debugging)
java -jar battle-viewer-1.1.1.jar
```

Local results never count for the ladder; upload for that.

## Scanner rules (summary)

Uploads are statically scanned. Jars referencing file,
network, reflection, thread, or process APIs are rejected
(`400`, code `robot_jar_rejected`, generic message for
non-admins) — stick to the robocode API and plain computation
(this template uses only `robocode.*` and `java.lang.Math`).
The jar must contain exactly one `.properties` file declaring
`robot.classname` (see
`src/main/resources/agent/TemplateBot.properties`), a matching
public robot class, and is capped at 1 MiB.
