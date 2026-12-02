import os
from uuid import uuid4

from flask import current_app
from werkzeug.utils import secure_filename

ALLOWED_EXTENSIONS = {'jar'}


def _upload_dest():
    return current_app.config.get('UPLOADED_ROBOTS_DEST', '/var/files/')


def save_robot_file(file):
    filename = secure_filename(file.filename)
    if '.' not in filename or filename.rsplit('.', 1)[1].lower() not in ALLOWED_EXTENSIONS:
        raise ValueError('Only jar files are allowed')
    # Unique stored name: uploading a new version (often the same jar
    # filename) must never overwrite a previous version's jar. The
    # classname_version prefix is preserved because battle-service
    # derives the robot name from the file name up to the first '_'.
    stem, _, ext = filename.rpartition('.')
    filename = f'{stem}-{uuid4().hex[:12]}.{ext}'
    dest = _upload_dest()
    os.makedirs(dest, exist_ok=True)
    file.save(os.path.join(dest, filename))
    return filename


def robot_file_url(file_name):
    # Absolute URL: battle-service downloads the jar over HTTP with
    # `new URL(...)`, which needs a scheme and host, and it rewrites
    # "localhost" to "robot-service" for in-network fetching.
    return f'http://localhost:8080/_uploads/robots/{file_name}'
