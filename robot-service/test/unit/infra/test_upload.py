import io
import os

import pytest
from flask import Flask
from werkzeug.datastructures import FileStorage

from robot_service.infra.upload import robot_file_url, save_robot_file


@pytest.fixture
def app(tmp_path):
    app = Flask(__name__)
    app.config['UPLOADED_ROBOTS_DEST'] = str(tmp_path)
    return app


def _file(name, content=b'fake jar bytes'):
    return FileStorage(stream=io.BytesIO(content), filename=name)


class TestSaveRobotFile:

    def test_save_jar_file(self, app, tmp_path):
        with app.app_context():
            filename = save_robot_file(_file('smoke.SmokeBotA_1.0.jar'))

        assert filename.startswith('smoke.SmokeBotA_1.0-')
        assert filename.endswith('.jar')
        saved = tmp_path / filename
        assert saved.exists()
        assert saved.read_bytes() == b'fake jar bytes'

    def test_save_rejects_non_jar(self, app):
        with app.app_context():
            with pytest.raises(ValueError, match='Only jar files are allowed'):
                save_robot_file(_file('robot.txt'))

    def test_save_rejects_extensionless_file(self, app):
        with app.app_context():
            with pytest.raises(ValueError, match='Only jar files are allowed'):
                save_robot_file(_file('robot'))

    def test_save_sanitizes_path_traversal(self, app, tmp_path):
        # A filename that tries to escape the upload directory must be
        # reduced to a plain name inside it.
        with app.app_context():
            filename = save_robot_file(_file('../../evil.jar'))

        assert filename.startswith('evil-') and filename.endswith('.jar')
        assert os.path.dirname(str(tmp_path / filename)) == str(tmp_path)
        assert (tmp_path / filename).exists()

    def test_robot_file_url(self):
        assert robot_file_url('smoke.SmokeBotA_1.0.jar') == (
            'http://localhost:8080/_uploads/robots/smoke.SmokeBotA_1.0.jar'
        )
