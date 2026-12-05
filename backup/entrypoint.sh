#!/bin/sh
#
# Starts the backup container: a daily dump, a weekly restore check, and a loop that
# answers "back up now" requests from the admin panel.
#
# The schedule is not baked into the image: the cron expressions come from the stack's
# environment (BACKUP_CRON, BACKUP_VERIFY_CRON), so a host can move the window without
# a new image.
set -eu

BACKUP_DIR=${BACKUP_DIR:-/backups}
REQUEST_DIR=${REQUEST_DIR:-/requests}
BACKUP_CRON=${BACKUP_CRON:-0 3 * * *}
VERIFY_CRON=${BACKUP_VERIFY_CRON:-0 4 * * 0}
ON_START=${BACKUP_ON_START:-true}

log() {
    printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"
}

mkdir -p "$BACKUP_DIR" "$REQUEST_DIR"
# The application asks for an extra backup by dropping a file here, and it runs as
# another user (UID 1001 in the app image), so the directory has to be writable by it.
# Only request files live here; the dumps themselves stay outside this directory.
chmod 0777 "$REQUEST_DIR" 2>/dev/null || true

mkdir -p /etc/crontabs
{
    echo "$BACKUP_CRON /usr/local/bin/backup.sh backup >> /proc/1/fd/1 2>&1"
    echo "$VERIFY_CRON /usr/local/bin/backup.sh verify >> /proc/1/fd/1 2>&1"
} > /etc/crontabs/root
chmod 0600 /etc/crontabs/root

if [ "$ON_START" = "true" ]; then
    # The first deploy should not wait a day for its first dump.
    log "taking the first backup"
    /usr/local/bin/backup.sh backup || true
fi

# The panel's button writes a request file; cron would take up to a minute to notice,
# so a small loop answers within seconds. backup.sh takes the lock itself, so this
# loop cannot collide with the cron runs.
(
    while :; do
        for request in "$REQUEST_DIR"/*.request; do
            [ -e "$request" ] || continue
            log "backup requested from the panel: $(basename "$request")"
            rm -f "$request"
            /usr/local/bin/backup.sh backup || true
        done
        sleep 2
    done
) &

exec crond -f -l 8
