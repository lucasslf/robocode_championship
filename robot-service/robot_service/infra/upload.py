import hashlib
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


def robot_file_sha256(file_name):
    """SHA-256 (hex) of a stored robot jar. This is the platform-
    recorded hash battle-service verifies before running the jar
    (battle-runner slice 3); computed from the bytes on disk, so it
    covers exactly what was saved at upload."""
    digest = hashlib.sha256()
    with open(os.path.join(_upload_dest(), file_name), 'rb') as jar:
        for chunk in iter(lambda: jar.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def robot_file_url(file_name):
    # Absolute URL: battle-service downloads the jar over HTTP with
    # `new URL(...)`, which needs a scheme and host, and it rewrites
    # "localhost" to "robot-service" for in-network fetching.
    return f'http://localhost:8080/_uploads/robots/{file_name}'


def stored_robot_file_size(file_name):
    """Size of a stored jar, 0 when the file is gone."""
    try:
        return os.path.getsize(os.path.join(_upload_dest(), file_name))
    except OSError:
        return 0


def uploaded_file_size(file):
    """Size of an uploaded file without consuming it."""
    stream = getattr(file, 'stream', file)
    try:
        position = stream.tell()
        stream.seek(0, os.SEEK_END)
        size = stream.tell()
        stream.seek(position)
        return size
    except (OSError, ValueError, AttributeError):
        return 0
