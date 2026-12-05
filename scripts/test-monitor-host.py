#!/usr/bin/env python3
"""Tests for scripts/monitor-host.py (stdlib unittest, run in CI).

Covers the pure evaluators (disk, backup age, battle stall,
containers/restart loops, last deploy), compose-ps parsing, alert
dedupe/cooldown/recovery, webhook payload + https guard, DOMAIN
extraction, and an end-to-end run against a temp deploy root with
docker/HTTP skipped.
"""

import importlib.util
import json
import os
import pathlib
import sqlite3
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
_spec = importlib.util.spec_from_file_location(
    'monitor_host', ROOT / 'scripts' / 'monitor-host.py')
monitor = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(monitor)

NOW = 1_800_000_000.0  # fixed epoch for evaluator tests


class DiskTest(unittest.TestCase):
    def test_thresholds(self):
        self.assertEqual(monitor.evaluate_disk(50, 10).status, 'ok')
        self.assertEqual(monitor.evaluate_disk(85, 10).status, 'warn')
        self.assertEqual(monitor.evaluate_disk(95, 10).status, 'crit')
        # Inodes can crit while bytes look fine.
        self.assertEqual(monitor.evaluate_disk(50, 99).status, 'crit')
        self.assertEqual(monitor.evaluate_disk(50, None).status, 'ok')


class BackupAgeTest(unittest.TestCase):
    def test_missing_is_crit(self):
        self.assertEqual(
            monitor.evaluate_backup_age(None, False).status, 'crit')

    def test_thresholds(self):
        self.assertEqual(
            monitor.evaluate_backup_age(1, True).status, 'ok')
        self.assertEqual(
            monitor.evaluate_backup_age(80, True).status, 'warn')
        self.assertEqual(
            monitor.evaluate_backup_age(200, True).status, 'crit')
        self.assertEqual(
            monitor.evaluate_backup_age(1, False).status, 'warn')

    def test_newest_backup_by_manifest_mtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / 'backups'
            old = root / 'predeploy-old'
            new = root / 'predeploy-new'
            for entry, age in ((old, 10 * 86400), (new, 3600)):
                entry.mkdir(parents=True)
                manifest = entry / 'manifest.txt'
                manifest.write_text('created_utc=x\n')
                os.utime(manifest, (NOW - age, NOW - age))
                os.utime(entry, (NOW - age, NOW - age))
            check = monitor.check_backup_age(tmp, NOW, 72, 168)
            self.assertEqual(check.status, 'ok')
            self.assertIn('1.0h', check.detail)


class BattlesTest(unittest.TestCase):
    def test_idle_ladder_is_ok(self):
        # No pending battles: an old last-finish is not a stall.
        check = monitor.evaluate_battles(
            0, None, NOW - 7 * 86400, 0, NOW)
        self.assertEqual(check.status, 'ok')

    def test_old_pending_is_stall(self):
        check = monitor.evaluate_battles(
            3, NOW - 45 * 60, NOW - 50 * 60, 0, NOW)
        self.assertEqual(check.status, 'crit')

    def test_pending_without_finishes_is_stall(self):
        check = monitor.evaluate_battles(
            2, NOW - 15 * 60, NOW - 60 * 60, 0, NOW)
        self.assertEqual(check.status, 'crit')

    def test_draining_backlog_warns_not_crits(self):
        check = monitor.evaluate_battles(
            200, NOW - 45 * 60, NOW - 2 * 60, 0, NOW)
        self.assertEqual(check.status, 'warn')

    def test_poison_pending_crits_even_while_finishing(self):
        check = monitor.evaluate_battles(
            5, NOW - 70 * 60, NOW - 2 * 60, 0, NOW)
        self.assertEqual(check.status, 'crit')

    def test_fresh_pending_is_ok(self):
        check = monitor.evaluate_battles(
            8, NOW - 5 * 60, NOW - 2 * 60, 0, NOW)
        self.assertEqual(check.status, 'ok')

    def test_failed_wave_warns(self):
        check = monitor.evaluate_battles(
            0, None, NOW - 60, 9, NOW)
        self.assertEqual(check.status, 'warn')

    def test_reads_sqlite_read_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            db = pathlib.Path(tmp) / 'championship.db'
            conn = sqlite3.connect(db)
            conn.execute(
                'CREATE TABLE battle_result (battle_id TEXT, '
                'status TEXT, created_at TEXT, finished_at TEXT)')
            fmt = '%Y-%m-%d %H:%M:%S'
            import datetime
            def stamp(epoch):
                return datetime.datetime.fromtimestamp(
                    epoch, datetime.timezone.utc).strftime(fmt)
            conn.executemany(
                'INSERT INTO battle_result VALUES (?, ?, ?, ?)', [
                    ('a', 'pending', stamp(NOW - 3600), None),
                    ('b', 'finished', stamp(NOW - 7200),
                     stamp(NOW - 7000)),
                ])
            conn.commit()
            conn.close()
            check = monitor.check_battles(str(db), NOW, 30, 5)
            self.assertEqual(check.status, 'crit')
            self.assertIn('1 pending', check.detail)

    def test_missing_db_is_crit(self):
        check = monitor.check_battles('/no/such.db', NOW, 30, 5)
        self.assertEqual(check.status, 'crit')


def _rows(**overrides):
    rows = [{'Service': svc, 'State': 'running', 'Health': '',
             'ID': f'id-{svc}'} for svc in monitor.EXPECTED_SERVICES]
    for row in rows:
        row.update(overrides.get(row['Service'], {}))
    return rows


class ContainersTest(unittest.TestCase):
    def test_all_running_ok(self):
        check = monitor.evaluate_containers(_rows(), {}, {})
        self.assertEqual(check.status, 'ok')

    def test_missing_and_stopped_are_crit(self):
        rows = [r for r in _rows() if r['Service'] != 'caddy']
        check = monitor.evaluate_containers(rows, {}, {})
        self.assertEqual(check.status, 'crit')
        self.assertIn('caddy missing', check.detail)
        check = monitor.evaluate_containers(
            _rows(**{'battle-runner': {'State': 'exited'}}), {}, {})
        self.assertEqual(check.status, 'crit')

    def test_unhealthy_is_crit(self):
        check = monitor.evaluate_containers(
            _rows(database={'Health': 'unhealthy'}), {}, {})
        self.assertEqual(check.status, 'crit')

    def test_restart_loop_delta(self):
        rows = _rows()
        warn = monitor.evaluate_containers(
            rows, {'web': 4}, {'web': 3})
        self.assertEqual(warn.status, 'warn')
        crit = monitor.evaluate_containers(
            rows, {'web': 9}, {'web': 3})
        self.assertEqual(crit.status, 'crit')
        # Recreated container resets the counter: not a restart loop.
        reset = monitor.evaluate_containers(
            rows, {'web': 0}, {'web': 9})
        self.assertEqual(reset.status, 'ok')
        # First run has no baseline.
        first = monitor.evaluate_containers(rows, {'web': 9}, {})
        self.assertEqual(first.status, 'ok')

    def test_check_containers_with_stubbed_docker(self):
        rows = _rows()
        calls = []

        class Result:
            def __init__(self, stdout='', returncode=0):
                self.stdout = stdout
                self.returncode = returncode

        def runner(command, cwd=None):
            calls.append(command)
            if 'ps' in command:
                return Result('\n'.join(json.dumps(r) for r in rows))
            if 'inspect' in command:
                return Result('\n'.join('0' for _ in rows))
            return Result(returncode=1)

        check, counts = monitor.check_containers(
            '/opt/robocode', ['docker'], {}, 3, runner=runner)
        self.assertEqual(check.status, 'ok')
        self.assertEqual(len(counts), len(rows))

        def failing_runner(command, cwd=None):
            return Result(returncode=1)

        check, _ = monitor.check_containers(
            '/opt/robocode', ['docker'], {}, 3, runner=failing_runner)
        self.assertEqual(check.status, 'crit')
        health = monitor.check_service_health(
            '/opt/robocode', ['docker'], runner=failing_runner)
        self.assertEqual(health.status, 'crit')
        self.assertIsNone(monitor.discover_championship_db(
            ['docker'], runner=failing_runner))

    def test_parse_compose_ps_both_shapes(self):
        rows = _rows()
        as_array = json.dumps(rows)
        as_lines = '\n'.join(json.dumps(r) for r in rows)
        self.assertEqual(monitor.parse_compose_ps(as_array), rows)
        self.assertEqual(monitor.parse_compose_ps(as_lines), rows)
        self.assertEqual(monitor.parse_compose_ps(''), [])


class LastDeployTest(unittest.TestCase):
    def test_statuses(self):
        self.assertEqual(
            monitor.evaluate_last_deploy(None, NOW).status, 'warn')
        ok = monitor.evaluate_last_deploy(
            {'status': 'success', 'sha': 'a' * 40,
             'finished_utc': '2027-01-15T08:00:00Z'}, NOW)
        self.assertEqual(ok.status, 'ok')
        for status in ('failed_rolled_back', 'rollback_failed',
                       'backup_aborted'):
            check = monitor.evaluate_last_deploy(
                {'status': status, 'sha': 'b' * 40}, NOW)
            self.assertEqual(check.status, 'crit', status)


class PublicHttpTest(unittest.TestCase):
    def test_domain_extraction_reads_only_domain(self):
        with tempfile.TemporaryDirectory() as tmp:
            env = pathlib.Path(tmp) / '.env'
            env.write_text(
                'SECRET_KEY=do-not-leak\n'
                'DOMAIN=example.sslip.io\n'
                'OTHER=also-secret\n')
            self.assertEqual(monitor.domain_from_env_file(env),
                             'example.sslip.io')
            env.write_text('DOMAIN=bad host;rm\n')
            self.assertIsNone(monitor.domain_from_env_file(env))
            self.assertIsNone(
                monitor.domain_from_env_file(pathlib.Path(tmp) / 'nope'))

    def test_no_url_warns(self):
        self.assertEqual(monitor.check_public_http(None).status, 'warn')

    def test_ok_and_failure(self):
        class Response:
            status = 200
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False
        check = monitor.check_public_http(
            'https://example.test/', opener=lambda req, timeout: Response())
        self.assertEqual(check.status, 'ok')

        def boom(req, timeout):
            raise OSError('down')
        check = monitor.check_public_http(
            'https://example.test/', opener=boom, attempts=1)
        self.assertEqual(check.status, 'crit')
        self.assertNotIn('example.test/', check.detail)


class AlertingTest(unittest.TestCase):
    def _checks(self, status='crit'):
        return [monitor.Check('disk', status, 'full'),
                monitor.Check('battles', 'ok', 'fine')]

    def test_dedupe_and_cooldown(self):
        checks = self._checks()
        state = {'last_alert_key': monitor.alert_key(checks),
                 'last_alert_at': NOW}
        send, recovered = monitor.should_alert(checks, state, NOW + 60, 3600)
        self.assertFalse(send)
        self.assertFalse(recovered)
        send, _ = monitor.should_alert(checks, state, NOW + 7200, 3600)
        self.assertTrue(send)
        # A different failing set alerts immediately.
        other = self._checks('warn')
        send, _ = monitor.should_alert(other, state, NOW + 60, 3600)
        self.assertTrue(send)

    def test_recovery(self):
        state = {'last_alert_key': 'disk:crit', 'last_alert_at': NOW}
        send, recovered = monitor.should_alert(
            self._checks('ok'), state, NOW + 60, 3600)
        self.assertFalse(send)
        self.assertTrue(recovered)

    def test_webhook_payload_and_https_guard(self):
        captured = {}

        class Response:
            status = 204
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False

        def opener(request, timeout):
            captured['url'] = request.full_url
            captured['payload'] = json.loads(request.data)
            return Response()

        self.assertTrue(monitor.send_webhook(
            'https://hooks.example.test/secret-path', self._checks(),
            opener=opener))
        self.assertIn('disk', captured['payload']['text'])
        self.assertEqual(captured['payload']['content'],
                         captured['payload']['text'])
        # Plain http to a non-localhost host is refused, unsent.
        self.assertFalse(monitor.send_webhook(
            'http://hooks.example.test/x', self._checks(), opener=opener))


class EndToEndTest(unittest.TestCase):
    def test_run_against_temp_deploy_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            backup = root / 'backups' / 'predeploy-test'
            backup.mkdir(parents=True)
            (backup / 'manifest.txt').write_text('created_utc=x\n')
            (root / '.last-deploy.json').write_text(json.dumps({
                'status': 'success', 'sha': 'a' * 40,
                'finished_utc': '2999-01-01T00:00:00Z'}))
            env = dict(os.environ)
            env.pop('MONITOR_ALERT_WEBHOOK_URL', None)
            result = subprocess.run(
                [sys.executable, str(ROOT / 'scripts' / 'monitor-host.py'),
                 '--deploy-root', tmp, '--skip-docker', '--skip-http',
                 '--ignore-deploy-lock', '--json'],
                capture_output=True, text=True, env=env, timeout=30)
            checks = {c['name']: c for c in json.loads(result.stdout)}
            self.assertEqual(checks['backup_age']['status'], 'ok')
            self.assertEqual(checks['last_deploy']['status'], 'ok')
            self.assertEqual(checks['containers']['status'], 'skip')
            self.assertIn(result.returncode, (0, 1))  # disk may warn
            state = json.loads(
                (root / '.monitor-state.json').read_text())
            self.assertIsInstance(state, dict)

    def test_deploy_lock_skips(self):
        with tempfile.TemporaryDirectory() as tmp:
            lock = pathlib.Path(tmp) / '.deploy.lock'
            lock.touch()
            self.assertFalse(monitor.deploy_in_progress(tmp))
            import fcntl
            handle = open(lock, 'r+')
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                self.assertTrue(monitor.deploy_in_progress(tmp))
            finally:
                handle.close()


if __name__ == '__main__':
    unittest.main()
