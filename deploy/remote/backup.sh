#!/usr/bin/env bash
# Daily backup of dev data (T005). Run on the remote host as the trustscf user.
#   crontab: 30 3 * * * /opt/trustscf/repo/deploy/remote/backup.sh >> /opt/trustscf/backup/backup.log 2>&1
# Backs up DATA, not images: containers are rebuilt from compose.yml.
#   - MySQL: logical dump of every database (consistent, InnoDB)
#   - SeaweedFS: tarball of the data volume (object store)
# Keeps KEEP_DAYS days. Copy /opt/trustscf/backup off the host before it expires.
set -euo pipefail
umask 077   # backups contain every row of every database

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
  # A read-only mount does not stop the running server from changing objects and
  # filer metadata while tar reads them. For a consistent snapshot, stop the
  # container (a few seconds at 03:30 UTC on a dev host) and always start it again.
  SEAWEED_WAS_RUNNING=0
  if docker ps --format '{{.Names}}' | grep -qx trustscf-seaweedfs; then
    SEAWEED_WAS_RUNNING=1
    trap 'docker start trustscf-seaweedfs >/dev/null' EXIT
    docker stop -t 30 trustscf-seaweedfs >/dev/null
  fi
  # tar runs as root inside the container (to read every file) but writes to
  # stdout, so the archive is created by this shell: owned by trustscf, mode 600.
  docker run --rm -v trustscf_seaweedfs-data:/data:ro busybox:1.37 tar czf - -C /data . \
    > "$BACKUP_DIR/seaweedfs-$STAMP.tar.gz.part"
  if [[ $SEAWEED_WAS_RUNNING -eq 1 ]]; then
    docker start trustscf-seaweedfs >/dev/null
    trap - EXIT
  fi
  mv "$BACKUP_DIR/seaweedfs-$STAMP.tar.gz.part" "$BACKUP_DIR/seaweedfs-$STAMP.tar.gz"
else
  log "seaweedfs volume missing, skipped"
fi

log "prune older than ${KEEP_DAYS} days"
find "$BACKUP_DIR" -maxdepth 1 -type f \( -name 'mysql-*.sql.gz' -o -name 'seaweedfs-*.tar.gz' \) \
  -mtime +"$KEEP_DAYS" -delete
log "done: $(ls -1 "$BACKUP_DIR" | grep -c -E '^(mysql|seaweedfs)-') files kept"
