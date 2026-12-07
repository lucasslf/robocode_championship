import hashlib
import os
import time
from uuid import uuid4

from flask import current_app
from werkzeug.utils import secure_filename

ALLOWED_EXTENSIONS = {'jar'}
# Robot.file_name / RobotVersion.file_name column width. A longer
# stored name fails at DB commit, after the file is saved -- the
# reliable orphan trigger of #162 -- so reject before saving.
MAX_STORED_FILE_NAME = 128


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
    if len(filename) > MAX_STORED_FILE_NAME:
        raise ValueError(
            'jar file name is too long (stored name would exceed '
            f'{MAX_STORED_FILE_NAME} characters); rename the jar')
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
    # Relative path, never an internal absolute URL: this field
    # is in guest-readable robot JSON, so http://localhost:8080
    # leaked deployment internals and was unusable externally
    # (jar downloads are not exposed on the public origin).
    # Internal consumers only need the file name:
    # battle-service's RobotDownloader extracts it and builds
    # the download URL from its configured robot-service origin.
    return f'/_uploads/robots/{file_name}'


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


def delete_robot_file(file_name):
    """Best-effort removal of a stored jar (orphan cleanup, #162)."""
    if not file_name or os.path.basename(file_name) != file_name:
        return
    try:
        os.remove(os.path.join(_upload_dest(), file_name))
    except OSError:
        pass


def list_stored_robot_files():
    """(file_name, mtime) for every jar in the upload directory."""
    dest = _upload_dest()
    try:
        names = os.listdir(dest)
    except OSError:
        return []
    files = []
    for name in names:
        if not name.lower().endswith('.jar'):
            continue
        try:
            files.append((name, os.path.getmtime(
                os.path.join(dest, name))))
        except OSError:
            continue
    return files


def sweep_orphan_files(known_file_names, grace_seconds=3600,
                       now=None):
    """Delete stored jars no DB row references (#162).

    Orphans bypass the per-user storage quota (which counts DB
    rows), so repeated failing uploads could fill the volume.
    The grace period protects an upload whose commit is still in
    flight. Returns how many files were removed.
    """
    cutoff = (time.time() if now is None else now) - grace_seconds
    removed = 0
    for name, mtime in list_stored_robot_files():
        if name not in known_file_names and mtime <= cutoff:
            delete_robot_file(name)
            removed += 1
    return removed
