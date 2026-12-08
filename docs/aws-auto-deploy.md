# Auto-deploy on merge

`.github/workflows/deploy.yml` deploys merged PRs to the robocode
EC2 host, **gated on CI for the exact SHA** (issue #151): it does
not trigger on push. It runs on `workflow_run` completion of the
"Smoke test" workflow and deploys only when that run succeeded for
a `master` push, using the run's `head_sha` — a red or still-running
CI cannot deploy, and the deployed tree is the tree CI tested. If
the SHA is no longer the `master` tip (a newer merge superseded it
while CI ran), the deploy is skipped; the newer SHA's own CI/deploy
decides, so production never rolls back to an older SHA. Manual
`workflow_dispatch` redeploys are guarded to the `master` ref and
additionally require an existing successful Smoke test run for that
SHA. GitHub OIDC assumes an AWS role, which sends an SSM Run
Command that checks out the SHA in `/opt/robocode` and runs
`docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build`.
No SSH, no stored AWS keys. Deploys are serialized
(`concurrency: deploy-production`).

The host runs `scripts/deploy-host.sh`, embedded verbatim in the
SSM command by the workflow (so the script version matches the
SHA being deployed):

1. Records the previous SHA.
2. **Pre-deploy backup of all state** into
   `/opt/robocode/backups/predeploy-<utc>-<prev-sha>-<pid>/`.
   Old backups are pruned before each new one so at most
   `DEPLOY_BACKUP_KEEP` (default 3) exist on disk — a merge
   burst must not stack snapshots until the disk fills: `mysql.sql.gz` (single-transaction
   `mysqldump` from inside the database container),
   `championship.db` (SQLite online-backup API against the
   `championship-data` volume, integrity-checked),
   `mongo.archive.gz` (`mongodump --db battle-service
   --excludeCollection=battle_recordings --archive --gzip`;
   recordings live in S3 and that collection dwarfs the rest,
   and rollback drops every Mongo collection except it), `robot-files.tar.gz` (uploaded jars volume),
   `recordings.tar.gz` (recordings volume), and `manifest.txt`
   (previous/target SHA, both alembic revisions, sha256 of every
   file). Any backup failure aborts the deploy before anything
   changes, after a best-effort `compose up` so a previously
   stopped stack is restarted; a failed rollback likewise
   attempts `compose up` rather than leaving containers stopped. Set `DEPLOY_BACKUP_S3_BUCKET=<bucket>` in the host
   `.env` (the existing backups bucket) to also copy a bundle
   tarball to `s3://<bucket>/predeploy/`; that copy is best-effort
   and the host directory is authoritative. Not backed up: Kafka
   (transport only — the databases above are authoritative;
   in-flight events may replay after a restore) and Caddy data
   (TLS certificates reissue automatically). Recordings already
   in S3 are durable and are not deleted on rollback.
3. Checks out the target SHA and `compose up -d --build`.
4. **Deep health check** (up to 300s): every long-running
   service running; robot/championship API round-trips and web
   answering inside the compose network; battle API accepting
   HTTP; MySQL ping; Kafka listing the battles topic; Mongo
   ping; battle-runner logs showing `SANDBOX ISOLATION: uid=10001-10064 ... required-controls=ok`
   and the sandbox firewall `OUTPUT DROP installed`, plus a
   live `iptables -C OUTPUT -m owner --uid-owner 10001-10064
   -j DROP` check inside the runner (the log tail is wide —
   20000 lines — so a no-change redeploy cannot scroll the
   startup lines out and false-fail into rollback). The
   workflow then also checks the public HTTPS root. After a
   successful deploy, per-SHA images older than the current
   and previous SHA are pruned (previous stays for rollback
   without a rebuild), so merge bursts cannot fill the disk
   with stale images.
5. **Automatic rollback**: any failure after checkout rolls back
   to the previous SHA and the workflow run fails. If the failed
   deploy ran a DB migration (either alembic revision differs
   from the backup manifest), the pre-deploy snapshots are
   restored first — app services stopped, checksums verified,
   MySQL tables dropped and dump reloaded, championship SQLite
   file replaced, robot jars / Mongo / recordings restored — so
   old code never runs against a new or half-applied schema;
   data written by the failed deploy after its migration is
   discarded with that schema. If no migration ran, live data is
   preserved and only the code rolls back. The backup/restore
   drill is `scripts/test-deploy-host.sh` (stubbed docker, run
   in CI). If rollback also fails, recovery is manual: SSM to
   the host, `cd /opt/robocode`, stop the app services
   (`docker compose -f docker-compose.yml -f docker-compose.prod.yml stop robot-service championship-service battle-service battle-runner web caddy`),
   restore from the newest `backups/predeploy-*/` directory
   (`gunzip -c mysql.sql.gz | docker compose ... exec -T database sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"'`
   after dropping existing tables; copy `championship.db` over
   the `championship-data` volume file and delete any
   `-wal`/`-shm` sidecars; drop every Mongo collection
   **except** `battle_recordings` (it is not in the archive —
   dropping the whole database would destroy the Mongo
   fallback recordings), then `mongorestore --archive --gzip
   --drop` into `battle-service-mongo`; untar
   `robot-files.tar.gz` / `recordings.tar.gz`
   into their volumes), then `git checkout -f <last-good-sha>`
   and compose up as above.

## One-time AWS/GitHub setup (account <aws-account-id>, ca-central-1)

1. IAM OIDC provider `token.actions.githubusercontent.com`
   (audience `sts.amazonaws.com`) if not present.
2. IAM role `github-robocode-deploy`:
   - Trust: OIDC provider, `aud` = `sts.amazonaws.com`,
     `sub` = `repo:lucasslf/robocode_championship:ref:refs/heads/master`
     and `repo:lucasslf/robocode_championship:environment:production`.
   - Policy: `ssm:SendCommand` on the instance
     `<instance-id>` and document `AWS-RunShellScript`;
     `ssm:GetCommandInvocation` on `*`.
3. GitHub repo secret `AWS_DEPLOY_ROLE_ARN` = role ARN.
4. GitHub repo variable `ROBOCODE_INSTANCE_ID` = `<instance-id>`.
5. GitHub environment `production` (no required reviewers, or
   deploys wait for approval — that defeats auto-deploy).

## Recording object storage (battle-runner slice 6)

Prod compose selects `RECORDING_STORE=s3` for battle-service
(API) and battle-runner, with the bucket name from
`RECORDING_S3_BUCKET` in the host `.env` (`/opt/robocode/.env`).
Until that variable is set, the app logs a loud warning and falls
back to the Mongo recording store, so deploys are safe before
this setup exists. One-time setup, in this order (bucket + IAM
first, env var last — setting the bucket before IAM works would
make new recording writes fail, best-effort and logged, while
battles continue):

1. Create a private S3 bucket in ca-central-1 (e.g.
   `robocode-recordings-<account-id>-ca-central-1`): block all
   public access, default encryption on. Versioning optional.
2. Attach this policy to the EC2 instance role (the role in the
   host's instance profile), scoped to the two prefixes the app
   uses:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "RecordingObjects",
         "Effect": "Allow",
         "Action": [
           "s3:PutObject",
           "s3:GetObject",
           "s3:DeleteObject"
         ],
         "Resource": [
           "arn:aws:s3:::<bucket>/recordings/*",
           "arn:aws:s3:::<bucket>/quarantine/*"
         ]
       },
       {
         "Sid": "ListRecordingsForRetention",
         "Effect": "Allow",
         "Action": "s3:ListBucket",
         "Resource": "arn:aws:s3:::<bucket>",
         "Condition": {
           "StringLike": {
             "s3:prefix": ["recordings/*", "quarantine/*"]
           }
         }
       }
     ]
   }
   ```

3. Raise the instance metadata hop limit to 2
   (`aws ec2 modify-instance-metadata-options --instance-id
   <instance-id> --http-put-response-hop-limit 2
   --http-endpoint enabled`), or containers on the Docker bridge
   cannot reach IMDS and the SDK credential chain finds no
   instance-role credentials. Only battle-role containers may
   use that path: `frontend` is internal (web has no egress),
   and each deploy installs a `DOCKER-USER` firewall chain
   dropping container traffic to the metadata addresses except
   from the battle `egress` subnet (#155). Verify after a
   deploy: `docker compose exec web node -e
   "fetch('http://169.254.169.254/latest/meta-data/')" ` must
   fail (the deploy health check asserts this), while
   battle-service S3 recording writes keep working.
4. Add `RECORDING_S3_BUCKET=<bucket>` to `/opt/robocode/.env`
   (region defaults to ca-central-1;
   `RECORDING_S3_REGION` overrides) and redeploy. Startup logs
   show `RECORDING STORE: s3+mongo-legacy`. Old Mongo recordings
   stay replayable via the legacy fallback and age out under
   retention; new battles write only S3 objects
   (`recordings/<battleId>.jsonl.gz`, rejected recordings under
   `quarantine/`).
5. Rollback: set `RECORDING_STORE=mongo` in `.env` and redeploy.

## Digest-pinned deploys (planned, #248)

Today the host rebuilds every image (`compose up -d --build` in
`scripts/deploy-host.sh`), so what ships is not byte-for-byte
what CI built or tested, and Maven/pip/npm dependencies are
resolved again on the host. The target state is: CI builds the
images once, pushes them to a registry, and the host deploys
the exact digests CI produced. This section is the scoped plan;
it is **not implemented yet** and the host build remains
load-bearing until every step below lands together.

Already in place (prep): images are tagged per-SHA
(`IMAGE_TAG=<sha>` in compose), base images are digest-pinned,
deploys are gated on CI success for the exact SHA, and rollback
keeps the previous SHA's images on the host.

Remaining work, in order:

1. **Registry choice (owner decision):** GHCR
   (`ghcr.io/lucasslf/...`, `packages: write` on the build job,
   host pulls with a read-only token) or ECR (host pulls via its
   instance role, no stored token; CI pushes via the existing
   OIDC role with a scoped ECR policy). ECR avoids a long-lived
   pull credential on the host; GHCR needs no new AWS resources.
2. **CI build/push job:** after the Smoke test workflow passes
   for a master SHA, build the four app images
   (robot-service, championship-service, battle-service, web)
   with the same Dockerfiles/compose build args, push tagged by
   SHA, and record the resulting `name@sha256:...` digests as a
   workflow artifact/output keyed by SHA. Battle-service and
   battle-runner share one image, as today.
3. **Deploy by digest:** `deploy.yml` passes the digest set for
   the SHA to `deploy-host.sh`, which writes a compose override
   (or env vars consumed by `docker-compose.prod.yml`) pinning
   each service `image:` to its digest, runs
   `compose pull` + `compose up -d --no-build`, and keeps the
   existing backup, deep health check and rollback behaviour
   unchanged. Rollback redeploys the previous SHA's digest set
   (still on the host / in the registry), never a rebuild.
4. **Fail-closed rules:** if the digest set for the target SHA
   is missing or a pull fails, abort before checkout/compose
   changes (current stack untouched); never fall back to
   `--build` silently, or the guarantee is void.
5. **Retention:** registry lifecycle policy keeping at least
   the current and previous deployed digest sets (plus a small
   window for manual rollback), mirroring the on-host image
   pruning that already exists.
6. **Verification:** first digest deploy is a no-op redeploy of
   the current master SHA; confirm `docker compose images`
   digests match the CI-recorded set, health checks pass, and
   a forced-failure drill rolls back to the previous digests.

Until then, dependency resolution on the host is the accepted
risk; the pinned engine jar is checksum-verified on every build
(`scripts/fetch-battle-engine.sh`) regardless.
