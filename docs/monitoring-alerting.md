# Monitoring and alerting

Audit + plumbing for the public-launch monitoring gate
(`docs/public-launch-checklist.md` sections 4 and 6), 2026-12-05.
Before this, the only health signal was at deploy time: the deep
health check in `scripts/deploy-host.sh`, the public-HTTPS check in
`.github/workflows/deploy.yml`, and the robot/championship `/health`
endpoints (Kafka consumer liveness) that nothing polled. A disk
filling, a battle stall, a restart loop, a stale backup, or a
failed deploy between merges reached nobody.

## What exists now (repo-side, no secrets required)

| Signal | Check | Where |
| --- | --- | --- |
| Public site down (incl. dead host) | HTTPS 200 every 15 min from outside | `.github/workflows/uptime.yml` (failed run = alert) |
| Disk / inode fill | warn ≥80%, crit ≥90% of deploy-root filesystem | `scripts/monitor-host.py` `disk` |
| Backup age | warn ≥72h, crit ≥168h since newest `backups/predeploy-*` manifest; none = crit | `backup_age` |
| Battle stall | pending ≥15m old with no finish in 15m (or a single battle pending ≥30m) = crit; championship `/health` also 503s `battle_stall` on the same signal (pending aging, finishes stopped); old-but-draining backlog = warn; ≥5 recently-scheduled battles failed in an hour = warn | `battles` (championship SQLite, read-only) |
| Container down / unhealthy / restart loop | every long-running compose service running; restart-count delta since previous run ≥3 = crit, ≥1 = warn | `containers` |
| Kafka consumer dead (standings freeze, site still 200) | robot/championship `/health` inside the compose network | `service_health` |
| Public path from the host (Caddy/TLS) | `https://$DOMAIN/` 200 (only the `DOMAIN` line of the host `.env` is read), or `MONITOR_PUBLIC_URL` | `public_http` |
| Deploy failure | `deploy-host.sh` writes `.last-deploy.json` (`success` / `failed_rolled_back` / `rollback_failed` / `backup_aborted` / `failed_no_rollback`); non-success stays crit until a deploy succeeds | `last_deploy`, plus the optional webhook step in `deploy.yml` |

The host monitor is stdlib-only, read-only against production
state, skips a run while a deploy holds `.deploy.lock`, and exits
0 ok / 1 warn / 2 crit. Alert delivery is one optional webhook
(see below) with dedupe by failing-check set, a 6h re-alert
cooldown, and a recovery message. Without a webhook, results land
in the journal and the exit code.

## Install on the host (owner, one time)

The repo cannot install this itself; it needs one SSM session:

```bash
cd /opt/robocode
sudo cp deploy/monitoring/robocode-monitor.service \
        deploy/monitoring/robocode-monitor.timer \
        /etc/systemd/system/
# Optional but recommended: alert webhook + threshold overrides.
# Create /etc/robocode-monitor.env (owned by ubuntu, chmod 600)
# containing e.g.
#   MONITOR_ALERT_WEBHOOK_URL=<https webhook URL>
# The payload is {"text": ..., "content": ..., "checks": [...]},
# which fits Slack-style (text) and Discord-style (content)
# incoming webhooks. Never commit this file or put the URL in
# the app .env.
sudo systemctl daemon-reload
sudo systemctl enable --now robocode-monitor.timer
systemctl list-timers robocode-monitor.timer
sudo systemctl start robocode-monitor.service   # one immediate run
journalctl -u robocode-monitor.service -n 50
```

Verify the alert path end to end before trusting it: temporarily
set a threshold that must trip (e.g. `MONITOR_DISK_WARN_PERCENT=1`
in `/etc/robocode-monitor.env`), start the service, confirm the
message arrives, then remove the override and confirm the recovery
message. Thresholds (all `MONITOR_*`, defaults in
`scripts/monitor-host.py --help`): disk warn/crit percent, backup
warn/crit hours, battle-stall minutes, failed-battles warn count,
restart-delta crit, alert cooldown hours, plus
`MONITOR_PUBLIC_URL`, `MONITOR_CHAMPIONSHIP_DB`,
`MONITOR_DOCKER_CMD`, `MONITOR_STATE_FILE` overrides.

For deploy-failure webhook alerts from GitHub Actions, set the
same webhook as the repo secret `MONITOR_ALERT_WEBHOOK_URL`
(Settings → Secrets and variables → Actions). Unset, that step is
a no-op. For the uptime workflow, set the repo variable
`PUBLIC_SITE_URL` when the brand/domain lands; until then it polls
the current unlisted host, matching `deploy.yml`.

## Remaining gaps / owner decisions

- **Alert channel choice is the owner's.** Nothing here picks a
  provider or holds a secret. Until the webhook (host env file +
  repo secret) and/or GitHub failure notifications are configured
  and verified, alerts exist only as journal lines, unit failures,
  and red workflow runs. Confirm GitHub notification settings
  actually deliver workflow-failure mail/push to a monitored
  inbox; the repo cannot control that.
- **Timer must be installed and verified on the live host** (above)
  before the launch-checklist monitoring gate can be checked off.
  The uptime workflow starts on its own once this is on `master`,
  but scheduled workflows can be delayed and are disabled after
  long inactivity on public repos — it is a backstop, not paging.
- **Backup freshness vs RPO:** backups are still pre-deploy only.
  The age check makes staleness loud (warn 72h / crit 168h) but
  does not create backups. Deciding the acceptable data-loss
  window, verifying the off-host S3 copy
  (`DEPLOY_BACKUP_S3_BUCKET`), and adding a scheduled backup if
  deploys can gap for weeks remain launch gates
  (`docs/public-launch-checklist.md` section 6).
- **429 / quota-hit alerting** (checklist section 4) is not
  implemented: rate limits are in-process counters with no metrics
  endpoint and no access-log format to scrape reliably. It needs a
  small counters/metrics surface (or structured 429 logging) in
  robot/championship-service first; scheduler pending depth is
  covered indirectly by the battle-stall check.
- **No metrics/history:** the monitor is point-in-time checks with
  a small state file (restart counts, last alert). Trends (disk
  growth rate, battle throughput, recording-storage growth, the
  "first thing that fills" from checklist section 6) need a
  metrics store or periodic snapshots if the owner wants them;
  thresholds above are the tripwires meanwhile.
- **Threshold tuning:** defaults are starting points for the
  current single host (e.g. a legitimately deep private-ladder
  queue warns as backlog while it drains). Watch the first weeks
  and tune via the `MONITOR_*` knobs rather than ignoring alerts.
