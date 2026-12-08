#!/usr/bin/env bash
# Daily backup of dev data (T005). Run on the remote host as the trustscf user.
#   crontab: 30 3 * * * /opt/trustscf/repo/deploy/remote/backup.sh >> /opt/trustscf/backup/backup.log 2>&1
# Backs up DATA, not images: containers are rebuilt from compose.yml.
#   - MySQL: logical dump of every database (consistent, InnoDB)
#   - SeaweedFS: tarball of the data volume (object store)
# Keeps KEEP_DAYS days. Copy /opt/trustscf/backup off the host before it expires.
set -euo pipefail

BACKUP_DIR="${BACKUP_DIR:-/opt/trustscf/backup}"
KEEP_DAYS="${KEEP_DAYS:-7}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$BACKUP_DIR"

log() { echo "$(date -u +%FT%TZ) $*"; }

if docker ps --format '{{.Names}}' | grep -qx trustscf-mysql; then
  log "mysql dump"
  # The password is read inside the container from its own environment, so it
  # never appears in this host's process list or logs.
  docker exec trustscf-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump -uroot \
      --all-databases --single-transaction --routines --events --triggers --set-gtid-purged=OFF' \
    | gzip > "$BACKUP_DIR/mysql-$STAMP.sql.gz.part"
  mv "$BACKUP_DIR/mysql-$STAMP.sql.gz.part" "$BACKUP_DIR/mysql-$STAMP.sql.gz"
else
  log "mysql not running, skipped"
fi

if docker volume inspect trustscf_seaweedfs-data >/dev/null 2>&1; then
  log "seaweedfs volume"
  docker run --rm -v trustscf_seaweedfs-data:/data:ro -v "$BACKUP_DIR":/backup \
    busybox:1.37 tar czf "/backup/seaweedfs-$STAMP.tar.gz" -C /data .
else
  log "seaweedfs volume missing, skipped"
fi

log "prune older than ${KEEP_DAYS} days"
find "$BACKUP_DIR" -maxdepth 1 -type f \( -name 'mysql-*.sql.gz' -o -name 'seaweedfs-*.tar.gz' \) \
  -mtime +"$KEEP_DAYS" -delete
log "done: $(ls -1 "$BACKUP_DIR" | grep -c -E '^(mysql|seaweedfs)-') files kept"
