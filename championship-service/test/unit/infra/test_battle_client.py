import io
import json
import urllib.error

from championship_service.infra import battle_client


class _Response(io.BytesIO):
    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()


def test_existing_recordings_returns_subset(monkeypatch):
    seen = {}

    def fake_urlopen(request, timeout):
        seen['url'] = request.full_url
        seen['body'] = json.loads(request.data.decode())
        return _Response(json.dumps(
            {'existing_battle_ids': ['a']}).encode())

    monkeypatch.setattr(
        battle_client.urllib.request, 'urlopen', fake_urlopen)
    assert battle_client.existing_recordings(['a', 'b', 'a', None]) \
        == {'a'}
    assert seen['url'].endswith('/battles/recordings/exists')
    assert seen['body'] == {'battle_ids': ['a', 'b']}


def test_existing_recordings_empty_needs_no_call(monkeypatch):
    def boom(request, timeout):
        raise AssertionError('no call expected')
    monkeypatch.setattr(
        battle_client.urllib.request, 'urlopen', boom)
    assert battle_client.existing_recordings([]) == set()
    assert battle_client.existing_recordings([None]) == set()


def test_existing_recordings_fails_open(monkeypatch):
    def down(request, timeout):
        raise urllib.error.URLError('connection refused')
    monkeypatch.setattr(
        battle_client.urllib.request, 'urlopen', down)
    assert battle_client.existing_recordings(['a']) is None

    monkeypatch.setattr(
        battle_client.urllib.request, 'urlopen',
        lambda request, timeout: _Response(b'{"nope": true}'))
    assert battle_client.existing_recordings(['a']) is None
