#!/bin/sh
# Issue #103: run as non-root. Entrypoint starts as root only to
# fix ownership of state volumes created by older root containers,
# then drops to the app user before exec'ing the server.
set -eu
if [ "$(id -u)" = "0" ]; then
    for d in /var/files /data; do
        [ -d "$d" ] && chown -R app:app "$d" 2>/dev/null || true
    done
    exec setpriv --reuid=app --regid=app --clear-groups --no-new-privs "$@"
fi
exec "$@"
