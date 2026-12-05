# Backups of the game database.
#
# The image is based on the same postgres:17-alpine as the database itself, so the
# pg_dump inside it always matches the server version — a client one major version
# behind refuses to dump, which is the usual way a backup silently stops working.
#
# Built and published by GitHub Actions (.github/workflows/image.yml) exactly like the
# application image, so the production host only pulls it (docker-compose.prod.yml).
FROM postgres:17-alpine

# coreutils for GNU date/stat (BusyBox's date cannot subtract months, which the monthly
# retention needs), tzdata for the container's TZ.
RUN apk add --no-cache coreutils tzdata

COPY backup.sh /usr/local/bin/backup.sh
COPY entrypoint.sh /usr/local/bin/entrypoint.sh
RUN chmod 0755 /usr/local/bin/backup.sh /usr/local/bin/entrypoint.sh

ENV BACKUP_DIR=/backups \
    REQUEST_DIR=/requests \
    BACKUP_KEEP_DAYS=14 \
    BACKUP_KEEP_MONTHS=6 \
    BACKUP_MAX_AGE_HOURS=36 \
    BACKUP_CRON="0 3 * * *" \
    BACKUP_VERIFY_CRON="0 4 * * 0" \
    BACKUP_ON_START=true \
    TZ=UTC

VOLUME ["/backups", "/requests"]

# A missing or failed backup is otherwise invisible until the day it is needed: the
# healthcheck makes `docker ps` and Portainer show `unhealthy`.
HEALTHCHECK --interval=15m --timeout=10s --start-period=3m --retries=3 \
    CMD ["/usr/local/bin/backup.sh", "health"]

ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
