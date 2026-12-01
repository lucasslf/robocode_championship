import io
from pathlib import Path
from unittest.mock import patch

import pytest
from flask import Flask

from robot_service.api import robot as robot_api
from robot_service.domain.repository import Repository

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'


@pytest.fixture
def client(tmp_path):
    app = Flask(__name__)
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    app.register_blueprint(robot_api.bp)
    return app.test_client(), tmp_path


def _upload_data(name, jar_bytes, filename='robot.jar'):
    return {'name': name, 'file': (io.BytesIO(jar_bytes), filename)}


class TestUploadScanAtTheRoute:

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_malicious_upload_rejected_with_no_row_and_no_event(
        self, mocked_repo, client
    ):
        test_client, _tmp_path = client
        jar = (FIXTURES / 'NetworkRobot.jar').read_bytes()

        resp = test_client.post(
            '/robots/',
            data=_upload_data('EvilNet', jar, 'evil.jar'),
            content_type='multipart/form-data',
        )

        assert resp.status_code == 400
        assert b'java/net/Socket' in resp.data
        # The scan runs before add_robot, so the repository is never
        # asked to save a row — and saving is what emits RobotCreated.
        mocked_repo.save.assert_not_called()

    @patch('robot_service.service.robot.Repository', autospec=Repository)
    def test_benign_upload_passes_scan_and_saves(self, mocked_repo, client):
        test_client, tmp_path = client
        jar = (FIXTURES / 'BenignUtilRobot.jar').read_bytes()

        resp = test_client.post(
            '/robots/',
            data=_upload_data('Benign', jar, 'benign.jar'),
            content_type='multipart/form-data',
        )

        assert resp.status_code == 200, resp.data
        mocked_repo.save.assert_called_once()
        # The scan read the upload first, so the saved file must still
        # hold every byte — the stream has to be rewound after scanning.
        saved = tmp_path / 'benign.jar'
        assert saved.exists()
        assert saved.read_bytes() == jar
