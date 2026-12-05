#!/bin/sh
#
# Backups of the game database: one compressed dump a day, a weekly check that the
# newest dump restores, and a retention that keeps two weeks of dailies plus the first
# dump of every month for half a year.
#
# The script is the whole logic; the container only starts it (entrypoint.sh) and asks
# it for a backup when the panel presses "back up now". It is deliberately POSIX sh
# with coreutils: the image is postgres:17-alpine, whose pg_dump matches the server.
#
# Usage: backup.sh backup|verify|health
#
# Exit code is 0 on success and non-zero on failure, so cron leaves a trace in the
# container log and the healthcheck can tell a fresh backup from a silent one.
set -eu

BACKUP_DIR=${BACKUP_DIR:-/backups}
REQUEST_DIR=${REQUEST_DIR:-/requests}
KEEP_DAYS=${BACKUP_KEEP_DAYS:-14}
KEEP_MONTHS=${BACKUP_KEEP_MONTHS:-6}
MAX_AGE_HOURS=${BACKUP_MAX_AGE_HOURS:-36}
PGHOST=${PGHOST:-postgres}
PGPORT=${PGPORT:-5432}
PGUSER=${PGUSER:-gomoku}
PGDATABASE=${PGDATABASE:-gomoku}

# Dump names sort chronologically, so they are also the order used by the panel.
PREFIX=gomoku-

log() {
    printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*"
}

timestamp() {
    date -u +%Y-%m-%dT%H:%M:%SZ
}

# A properties file the application reads (java.util.Properties): one key=value per
# line, written to a temporary file first so a reader never sees half of it.
write_status() {
    target=$1
    shift
    tmp="$target.tmp"
    : > "$tmp"
    for pair in "$@"; do
        key=${pair%%=*}
        value=${pair#*=}
        printf '%s=%s\n' "$key" "$(printf '%s' "$value" | tr '\n\r' '  ' | tr -d '\\')" >> "$tmp"
    done
    mv "$tmp" "$target"
}

require_pg() {
    if [ -z "${PGPASSWORD:-}" ]; then
        log "PGPASSWORD is not set: cannot reach the database"
        exit 1
    fi
}

# ── Lock ───────────────────────────────────────────────────────────────────────
# A weekly verification may still be restoring when the daily dump starts, and a
# request from the panel may arrive at the same moment. Only one run at a time.
LOCK_HELD=0

acquire_lock() {
    mkdir -p "$BACKUP_DIR"
    # A lock left behind by a killed process must not stop backups forever.
    if [ -d "$BACKUP_DIR/.lock" ]; then
        age=$(( $(date -u +%s) - $(stat -c %Y "$BACKUP_DIR/.lock" 2>/dev/null || date -u +%s) ))
        if [ "$age" -gt 7200 ]; then
            log "removing a stale lock (${age}s old)"
            rmdir "$BACKUP_DIR/.lock" 2>/dev/null || true
        fi
    fi
    i=0
    while ! mkdir "$BACKUP_DIR/.lock" 2>/dev/null; do
        i=$((i + 1))
        if [ "$i" -ge 60 ]; then
            log "another run is still working, giving up"
            exit 0
        fi
        sleep 2
    done
    LOCK_HELD=1
}

release_lock() {
    if [ "$LOCK_HELD" = "1" ]; then
        rmdir "$BACKUP_DIR/.lock" 2>/dev/null || true
        LOCK_HELD=0
    fi
}

trap 'release_lock' EXIT INT TERM

# ── Retention ──────────────────────────────────────────────────────────────────
# Everything older than KEEP_DAYS goes, except the first dump of the last KEEP_MONTHS
# months. Monthly points are what saves you from corruption noticed too late: the
# daily copies of that week are already gone by then.
prune() {
    now=$(date -u +%s)
    daily_cutoff=$((now - KEEP_DAYS * 86400))

    protected=""
    i=0
    while [ "$i" -lt "$KEEP_MONTHS" ]; do
        month=$(date -u -d "$(date -u +%Y-%m-01) -$i month" +%Y-%m)
        first=$(ls "$BACKUP_DIR/$PREFIX$month"-*.dump 2>/dev/null | sort | head -n 1 || true)
        if [ -n "$first" ]; then
            protected="$protected $(basename "$first")"
        fi
        i=$((i + 1))
    done

    for dump in "$BACKUP_DIR/$PREFIX"*.dump; do
        [ -e "$dump" ] || continue
        name=$(basename "$dump")
        modified=$(stat -c %Y "$dump")
        [ "$modified" -ge "$daily_cutoff" ] && continue
        case " $protected " in
            *" $name "*) continue ;;
        esac
        log "retention: removing $name"
        rm -f "$dump" "$dump.sha256"
    done

    # A dump interrupted by a kill leaves a .part file; it is never restored, so drop it.
    find "$BACKUP_DIR" -maxdepth 1 -name ".$PREFIX*.part" -mtime +1 -delete 2>/dev/null || true
}

# ── Backup ─────────────────────────────────────────────────────────────────────
do_backup() {
    require_pg
    acquire_lock
    mkdir -p "$BACKUP_DIR"

    at=$(timestamp)
    name="$PREFIX$(date -u +%Y-%m-%d_%H%M%S).dump"
    partial="$BACKUP_DIR/.$name.part"

    log "backup: $name"
    if ! pg_dump -Fc -Z6 -f "$partial" \
            -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$PGDATABASE"; then
        rm -f "$partial"
        write_status "$BACKUP_DIR/backup-status.properties" \
            "result=failed" "at=$at" "file=$name" "bytes=0" \
            "message=pg_dump failed"
        log "backup FAILED: pg_dump returned an error"
        exit 1
    fi

    mv "$partial" "$BACKUP_DIR/$name"
    chmod 0644 "$BACKUP_DIR/$name"
    sha256sum "$BACKUP_DIR/$name" | awk '{print $1}' > "$BACKUP_DIR/$name.sha256"
    bytes=$(stat -c %s "$BACKUP_DIR/$name")

    write_status "$BACKUP_DIR/backup-status.properties" \
        "result=ok" "at=$at" "file=$name" "bytes=$bytes" "message="
    log "backup ok: $name ($bytes bytes)"

    prune
}

# ── Verification ───────────────────────────────────────────────────────────────
# A backup that has never been restored is a hope, not a backup (USER_ACTION.md §13).
# The newest dump is restored into a throwaway database, the schema and the data are
# read, and the database is dropped again. Nothing touches the live one.
VERIFY_DB=""

drop_verify_database() {
    if [ -n "$VERIFY_DB" ]; then
        dropdb -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" --if-exists "$VERIFY_DB" >/dev/null 2>&1 || true
        VERIFY_DB=""
    fi
}

verify_failed() {
    # $1 — reason; the status is written before the exit code stops the script.
    write_status "$BACKUP_DIR/verify-status.properties" \
        "result=failed" "at=$(timestamp)" "file=$VERIFY_FILE" "message=$1" "detail="
    log "verification FAILED: $1"
    exit 1
}

do_verify() {
    require_pg
    acquire_lock
    trap 'drop_verify_database; release_lock' EXIT INT TERM

    VERIFY_AT=$(timestamp)
    VERIFY_FILE=$(ls "$BACKUP_DIR/$PREFIX"*.dump 2>/dev/null | sort | tail -n 1 || true)
    [ -n "$VERIFY_FILE" ] || verify_failed "no backup to verify"
    VERIFY_FILE=$(basename "$VERIFY_FILE")
    dump="$BACKUP_DIR/$VERIFY_FILE"
    log "verification: restoring $VERIFY_FILE"

    # The checksum was written next to the dump; a mismatch is corruption on disk, and
    # restoring such a file would only waste time.
    if [ -f "$dump.sha256" ]; then
        expected=$(cat "$dump.sha256")
        actual=$(sha256sum "$dump" | awk '{print $1}')
        if [ "$expected" != "$actual" ]; then
            verify_failed "checksum mismatch: the dump is damaged"
        fi
    fi

    VERIFY_DB="gomoku_verify_$$_$(date -u +%Y%m%d%H%M%S)"
    if ! createdb -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" "$VERIFY_DB"; then
        verify_failed "cannot create the verification database (does PGUSER have CREATEDB?)"
    fi

    if ! pg_restore --no-owner --no-privileges --exit-on-error \
            -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$VERIFY_DB" "$dump"; then
        verify_failed "pg_restore failed"
    fi

    required=$(psql -At -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$VERIFY_DB" -c \
        "select count(*) from information_schema.tables
          where table_schema = 'public'
            and table_name in ('users', 'games', 'moves', 'flyway_schema_history')") \
        || verify_failed "cannot read the restored schema"
    if [ "$(printf '%s' "$required" | tr -d '[:space:]')" != "4" ]; then
        verify_failed "the restored schema is incomplete (expected 4 core tables, found $required)"
    fi

    broken=$(psql -At -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$VERIFY_DB" -c \
        "select count(*) from flyway_schema_history where success is not true") \
        || verify_failed "cannot read the migration history"
    if [ "$(printf '%s' "$broken" | tr -d '[:space:]')" != "0" ]; then
        verify_failed "the migration history has failed entries"
    fi

    # Counting every table is what actually reads the data pages: a dump can restore its
    # schema and still be truncated in the middle of a table.
    raw_counts=$(psql -At -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$VERIFY_DB" -c \
        "select 'users=' || count(*) from users
         union all select 'games=' || count(*) from games
         union all select 'moves=' || count(*) from moves") \
        || verify_failed "cannot count rows in the restored database"
    tables=$(psql -At -h "$PGHOST" -p "$PGPORT" -U "$PGUSER" -d "$VERIFY_DB" -c \
        "select count(*) from information_schema.tables where table_schema = 'public'") \
        || verify_failed "cannot read the restored schema"
    counts=$(printf '%s' "$raw_counts" | tr '\n' ' ' | sed 's/ $//')

    drop_verify_database
    write_status "$BACKUP_DIR/verify-status.properties" \
        "result=ok" "at=$VERIFY_AT" "file=$VERIFY_FILE" "message=" \
        "detail=tables=$tables ${counts}"
    log "verification ok: $VERIFY_FILE ($tables tables, $counts)"
}

# ── Healthcheck ────────────────────────────────────────────────────────────────
# Stale or failed means the container is unhealthy in `docker ps` / Portainer, which is
# the only way a silent cron failure becomes visible without an e-mail.
check_health() {
    newest=$(ls "$BACKUP_DIR/$PREFIX"*.dump 2>/dev/null | sort | tail -n 1 || true)
    if [ -z "$newest" ]; then
        echo "no backups yet"
        exit 1
    fi
    age_hours=$(( ($(date -u +%s) - $(stat -c %Y "$newest")) / 3600 ))
    if [ "$age_hours" -gt "$MAX_AGE_HOURS" ]; then
        echo "the newest backup is ${age_hours}h old (limit ${MAX_AGE_HOURS}h)"
        exit 1
    fi
    result=$(sed -n 's/^result=//p' "$BACKUP_DIR/backup-status.properties" 2>/dev/null | head -n 1 || true)
    if [ "$result" = "failed" ]; then
        echo "the last backup failed"
        exit 1
    fi
    echo "last backup ${age_hours}h ago"
}

case "${1:-backup}" in
    backup) do_backup ;;
    verify) do_verify ;;
    health) check_health ;;
    *)
        echo "usage: backup.sh backup|verify|health" >&2
        exit 2
        ;;
esac
