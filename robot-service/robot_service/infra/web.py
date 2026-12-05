import os

from flask import send_from_directory


def init_web(app):
    # Reject oversized bodies before Werkzeug spools them to disk
    # (security review #11): jars are capped at 1 MiB by the
    # scanner, so 2 MiB leaves room for multipart overhead.
    try:
        app.config['MAX_CONTENT_LENGTH'] = int(os.environ.get(
            'MAX_UPLOAD_REQUEST_BYTES', 2 * 1024 * 1024))
    except ValueError:
        app.config['MAX_CONTENT_LENGTH'] = 2 * 1024 * 1024
    from robot_service.api import admin, auth, robot
    app.register_blueprint(robot.bp)
    app.register_blueprint(auth.bp)
    app.register_blueprint(admin.bp)

    # Serve uploaded robot jars back over HTTP. battle-service downloads
    # them from the URL in the RobotCreated event; the old Flask-Uploads
    # setup registered this route, the plain-Werkzeug upload rewrite did not.
    @app.route('/_uploads/robots/<path:filename>', methods=['GET'])
    def serve_robot_file(filename):
        return send_from_directory(
            app.config.get('UPLOADED_ROBOTS_DEST', '/var/files/'), filename)
