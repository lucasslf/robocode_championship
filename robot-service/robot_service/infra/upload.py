import os

from flask import current_app
from werkzeug.utils import secure_filename

ALLOWED_EXTENSIONS = {'jar'}


def _upload_dest():
    return current_app.config.get('UPLOADED_ROBOTS_DEST', '/var/files/')


def save_robot_file(file):
    filename = secure_filename(file.filename)
    if '.' not in filename or filename.rsplit('.', 1)[1].lower() not in ALLOWED_EXTENSIONS:
        raise ValueError('Only jar files are allowed')
    dest = _upload_dest()
    os.makedirs(dest, exist_ok=True)
    file.save(os.path.join(dest, filename))
    return filename


def robot_file_url(file_name):
    # Absolute URL: battle-service downloads the jar over HTTP with
    # `new URL(...)`, which needs a scheme and host, and it rewrites
    # "localhost" to "robot-service" for in-network fetching.
    return f'http://localhost:8080/_uploads/robots/{file_name}'
