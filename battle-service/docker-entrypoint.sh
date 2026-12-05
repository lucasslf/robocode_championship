#!/bin/sh
# Sandbox network firewall (adversarial review 2026-12-04, critical):
# the per-battle sandbox JVM drops to BATTLE_SANDBOX_UID, so an
# iptables owner-match OUTPUT DROP for that UID blocks ALL sandbox
# network (internal compose services, IMDS credentials, internet)
# while the root supervisor keeps its Kafka/Mongo/S3 access. This
# needs only NET_ADMIN, unlike netns which needs CAP_SYS_ADMIN
# under Docker defaults. BATTLE_SANDBOX_FIREWALL:
#   required - refuse to start if the rule cannot be installed
#   on       - install if possible, loud warning otherwise
#   off      - skip (dev only)
set -u

mode="${BATTLE_SANDBOX_FIREWALL:-off}"
uid="${BATTLE_SANDBOX_UID:-10001}"

if [ "$mode" != "off" ]; then
    ok=1
    if [ "$(id -u)" != "0" ]; then
        echo "SANDBOX FIREWALL: not root, cannot install uid=$uid OUTPUT DROP" >&2
        ok=0
    else
        for ipt in iptables ip6tables; do
            if command -v "$ipt" >/dev/null 2>&1; then
                if ! "$ipt" -C OUTPUT -m owner --uid-owner "$uid" -j DROP 2>/dev/null; then
                    if ! "$ipt" -A OUTPUT -m owner --uid-owner "$uid" -j DROP 2>/dev/null; then
                        echo "SANDBOX FIREWALL: $ipt rule install failed (NET_ADMIN cap missing?)" >&2
                        ok=0
                    fi
                fi
            elif [ "$ipt" = "iptables" ]; then
                echo "SANDBOX FIREWALL: iptables binary missing" >&2
                ok=0
            fi
        done
    fi
    if [ "$ok" = "1" ]; then
        echo "SANDBOX FIREWALL: uid=$uid OUTPUT DROP installed (sandbox has no network)"
    elif [ "$mode" = "required" ]; then
        echo "SANDBOX FIREWALL: required but unavailable; refusing to start runner" >&2
        exit 1
    else
        echo "SANDBOX FIREWALL: WARNING unavailable; sandbox battles run WITH network" >&2
    fi
fi

# Issue #103: API role runs non-root (runner supervisor stays
# root by design: it drops sandbox JVMs to uid 10001 and installs
# the firewall rule). Fix recordings volume ownership first.
if [ "${BATTLE_ROLE:-}" = "api" ] && [ "$(id -u)" = "0" ]; then
    [ -d /recordings ] && chown -R battleapi:battleapi /recordings 2>/dev/null || true
    exec setpriv --reuid=battleapi --regid=battleapi --clear-groups --no-new-privs \
        java -Djava.security.egd=file:/dev/./urandom -jar /app.jar "$@"
fi

exec java -Djava.security.egd=file:/dev/./urandom -jar /app.jar "$@"
