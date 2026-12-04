# Auto-deploy on merge

`.github/workflows/deploy.yml` deploys every push to `master`
(i.e. every merged PR) to the robocode EC2 host: GitHub OIDC
assumes an AWS role, which sends an SSM Run Command that checks
out the merged SHA in `/opt/robocode` and runs
`docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build`,
then health-checks the site. No SSH, no stored AWS keys.
Deploys are serialized (`concurrency: deploy-production`).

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
