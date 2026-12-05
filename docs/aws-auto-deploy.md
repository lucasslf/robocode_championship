# Auto-deploy on merge

`.github/workflows/deploy.yml` deploys every push to `master`
(i.e. every merged PR) to the robocode EC2 host: GitHub OIDC
assumes an AWS role, which sends an SSM Run Command that checks
out the merged SHA in `/opt/robocode` and runs
`docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build`.
No SSH, no stored AWS keys. Deploys are serialized
(`concurrency: deploy-production`), and `workflow_dispatch` is
guarded to the `master` ref only — dispatching from any other
branch skips the job instead of shipping unreviewed code.

The host runs `scripts/deploy-host.sh`, embedded verbatim in the
SSM command by the workflow (so the script version matches the
SHA being deployed):

1. Records the previous SHA.
2. **Pre-deploy backup**: `mysqldump` (single-transaction, from
   inside the database container) gzipped to
   `/opt/robocode/backups/predeploy-<utc>-<prev-sha>.sql.gz`,
   pruned after 14 days. A failed dump aborts the deploy before
   anything changes. Set `DEPLOY_BACKUP_S3_BUCKET=<bucket>` in
   the host `.env` (the existing backups bucket) to also copy
   each dump to `s3://<bucket>/predeploy/`; that copy is
   best-effort and the host file is authoritative.
3. Checks out the target SHA and `compose up -d --build`.
4. **Deep health check** (up to 300s): every long-running
   service running; robot/championship API round-trips and web
   answering inside the compose network; battle API accepting
   HTTP; MySQL ping; Kafka listing the battles topic; Mongo
   ping; battle-runner logs showing `SANDBOX ISOLATION: uid=10001-10064 ... required-controls=ok`
   and the sandbox firewall `OUTPUT DROP installed`. The
   workflow then also checks the public HTTPS root.
5. **Automatic rollback**: any failure after checkout redeploys
   the previous SHA (checkout + build + same health check) and
   the workflow run fails. If rollback also fails, recovery is
   manual: SSM to the host, `cd /opt/robocode`,
   `git checkout -f <last-good-sha>`, compose up as above; the
   pre-deploy dump restores with
   `gunzip -c <dump> | docker compose ... exec -T database sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" "$MYSQL_DATABASE"'`.

## One-time AWS/GitHub setup (account 873363246122, ca-central-1)

1. IAM OIDC provider `token.actions.githubusercontent.com`
   (audience `sts.amazonaws.com`) if not present.
2. IAM role `github-robocode-deploy`:
   - Trust: OIDC provider, `aud` = `sts.amazonaws.com`,
     `sub` = `repo:lucasslf/robocode_championship:ref:refs/heads/master`
     and `repo:lucasslf/robocode_championship:environment:production`.
   - Policy: `ssm:SendCommand` on the instance
     `i-092fb5e97f0dcd2c9` and document `AWS-RunShellScript`;
     `ssm:GetCommandInvocation` on `*`.
3. GitHub repo secret `AWS_DEPLOY_ROLE_ARN` = role ARN.
4. GitHub repo variable `ROBOCODE_INSTANCE_ID` = `i-092fb5e97f0dcd2c9`.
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
   i-092fb5e97f0dcd2c9 --http-put-response-hop-limit 2
   --http-endpoint enabled`), or containers on the Docker bridge
   cannot reach IMDS and the SDK credential chain finds no
   instance-role credentials.
4. Add `RECORDING_S3_BUCKET=<bucket>` to `/opt/robocode/.env`
   (region defaults to ca-central-1;
   `RECORDING_S3_REGION` overrides) and redeploy. Startup logs
   show `RECORDING STORE: s3+mongo-legacy`. Old Mongo recordings
   stay replayable via the legacy fallback and age out under
   retention; new battles write only S3 objects
   (`recordings/<battleId>.jsonl.gz`, rejected recordings under
   `quarantine/`).
5. Rollback: set `RECORDING_STORE=mongo` in `.env` and redeploy.
