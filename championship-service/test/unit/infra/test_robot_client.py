"""Robot-service client pagination: the catalog endpoint is
bounded, so membership sync must page through every robot and
fail closed on a partial/malformed reply instead of deactivating
the robots it failed to see."""
from unittest.mock import patch

import pytest

from championship_service.infra import robot_client


def _pages(pages, total):
    """Fake _get_json_with_headers serving (rows, headers) pages
    keyed by offset."""
    calls = []

    def fake(path, headers=None):
        calls.append(path)
        offset = int(path.rsplit('offset=', 1)[1])
        return pages[offset], {'X-Total-Count': str(total)}

    return fake, calls


def test_list_robots_pages_through_catalog():
    first = [{'id': str(i)} for i in range(200)]
    rest = [{'id': '200'}, {'id': '201'}]
    fake, calls = _pages({0: first, 200: rest}, total=202)
    with patch.object(
            robot_client, '_get_json_with_headers', fake):
        robots = robot_client.list_robots()
    assert [r['id'] for r in robots] == [str(i) for i in range(202)]
    assert calls == [
        '/robots/?limit=200&offset=0',
        '/robots/?limit=200&offset=200',
    ]


def test_list_robots_incomplete_page_fails_closed():
    fake, _calls = _pages({0: [{'id': '1'}], 1: []}, total=5)
    with patch.object(
            robot_client, '_get_json_with_headers', fake):
        with pytest.raises(robot_client.RobotServiceError):
            robot_client.list_robots()


def test_list_robots_malformed_reply_fails_closed():
    fake, _calls = _pages({0: {'robots': []}}, total=0)
    with patch.object(
            robot_client, '_get_json_with_headers', fake):
        with pytest.raises(robot_client.RobotServiceError):
            robot_client.list_robots()


def test_get_robots_chunks_at_batch_bound():
    ids = [str(i) for i in range(450)]
    calls = []

    def fake(path, headers=None):
        calls.append(path)
        return [{'id': value}
                for value in path.removeprefix('/robots/').split(',')]

    with patch.object(robot_client, '_get_json', fake):
        robots = robot_client.get_robots(ids)
    assert [r['id'] for r in robots] == ids
    assert [len(call.removeprefix('/robots/').split(','))
            for call in calls] == [200, 200, 50]


def test_get_versions_pages_and_missing_robot_is_empty():
    fake, calls = _pages({0: [{'id': 'v1'}]}, total=1)
    with patch.object(
            robot_client, '_get_json_with_headers', fake):
        assert robot_client.get_versions('robot-1') == [{'id': 'v1'}]
    assert calls == ['/robots/robot-1/versions?limit=200&offset=0']

    def missing(path, headers=None):
        return None, {}

    with patch.object(
            robot_client, '_get_json_with_headers', missing):
        assert robot_client.get_versions('gone') == []
