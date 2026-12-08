#!/usr/bin/env bash
# TrustSCF remote host bootstrap (T014).
# Target: Ubuntu 22.04. Run as root (directly, or via sudo from the cloud's
# default user) *after* key login works, e.g.
#   AWS:    scp bootstrap.sh ubuntu@<host>: && ssh ubuntu@<host> 'sudo bash bootstrap.sh'
#   Aliyun: scp bootstrap.sh root@<host>:   && ssh root@<host> 'DOCKER_APT_MIRROR=https://mirrors.aliyun.com/docker-ce bash bootstrap.sh'
# The new app user gets the SSH keys of the user who ran the script
# (SUDO_USER, else root).
# Optional env:
#   DOCKER_APT_MIRROR  default https://download.docker.com
#   REGISTRY_MIRROR    Docker Hub registry mirror URL (mainland China only)
# Idempotent: safe to re-run.
set -euo pipefail

APP_USER=trustscf
SWAP_SIZE=2G
REGISTRY_MIRROR="${REGISTRY_MIRROR:-}"
DOCKER_APT_MIRROR="${DOCKER_APT_MIRROR:-https://download.docker.com}"
KEY_OWNER="${SUDO_USER:-root}"
KEY_FILE="$(getent passwd "$KEY_OWNER" | cut -d: -f6)/.ssh/authorized_keys"

log() { printf '\n==> %s\n' "$*"; }

[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }

# Safety: refuse to disable password login unless the caller already has a key.
# Skip lines with options (e.g. AWS puts a forced "login as ubuntu" command in root's file).
if ! grep -qE '^(ssh-|ecdsa-)' "$KEY_FILE" 2>/dev/null; then
  echo "$KEY_FILE has no usable key; set up key login first" >&2
  exit 1
fi

log "1/7 packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get install -y ca-certificates curl gnupg ufw fail2ban git make

log "2/7 swap ${SWAP_SIZE}"
if ! swapon --show | grep -q '/swapfile'; then
  fallocate -l "$SWAP_SIZE" /swapfile
  chmod 600 /swapfile
  mkswap /swapfile
  swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
sysctl -w vm.swappiness=10 >/dev/null
echo 'vm.swappiness=10' > /etc/sysctl.d/99-trustscf.conf

log "3/7 docker (${DOCKER_APT_MIRROR})"
if ! command -v docker >/dev/null; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL "${DOCKER_APT_MIRROR}/linux/ubuntu/gpg" \
    | gpg --dearmor -o /etc/apt/keyrings/docker.gpg
  chmod a+r /etc/apt/keyrings/docker.gpg
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] ${DOCKER_APT_MIRROR}/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
    > /etc/apt/sources.list.d/docker.list
  apt-get update -y
  apt-get install -y docker-ce docker-ce-cli containerd.io docker-compose-plugin
fi
mkdir -p /etc/docker
if [[ -n "$REGISTRY_MIRROR" ]]; then
  MIRRORS="\"registry-mirrors\": [\"$REGISTRY_MIRROR\"],"
else
  MIRRORS=""
fi
cat > /etc/docker/daemon.json <<JSON
{
  $MIRRORS
  "log-driver": "json-file",
  "log-opts": { "max-size": "20m", "max-file": "3" }
}
JSON
systemctl enable --now docker
systemctl restart docker

log "4/7 app user ${APP_USER} (no docker group; restricted sudo entry only)"
id "$APP_USER" >/dev/null 2>&1 || useradd -m -s /bin/bash "$APP_USER"
# Membership of the docker group equals root on the host, so the agent account
# must not have it. Remove it if an older bootstrap added it.
if id -nG "$APP_USER" | tr ' ' '\n' | grep -qx docker; then
  gpasswd -d "$APP_USER" docker
fi
install -d -m 700 -o "$APP_USER" -g "$APP_USER" "/home/$APP_USER/.ssh"
# Merge, never overwrite: keys added later (e.g. for an agent or another
# developer) must survive a re-run. Only the operator's keys are managed here.
APP_KEYS="/home/$APP_USER/.ssh/authorized_keys"
touch "$APP_KEYS"
mapfile -t EXISTING_KEYS < "$APP_KEYS"
while IFS= read -r key; do
  grep -qxF -- "$key" "$APP_KEYS" || printf '%s\n' "$key" >> "$APP_KEYS"
done < <(grep -E '^(ssh-|ecdsa-)' "$KEY_FILE")
# Re-run check: every line that was there before must still be there.
for line in "${EXISTING_KEYS[@]}"; do
  grep -qxF -- "$line" "$APP_KEYS" || { echo "lost an existing key in $APP_KEYS" >&2; exit 1; }
done
chown "$APP_USER:$APP_USER" "$APP_KEYS"
chmod 600 "$APP_KEYS"
# /opt/trustscf itself must be root-owned: whoever can write it can rename the
# root-owned deploy checkout and plant a Makefile that trustscf-deps runs as root.
install -d -m 755 -o root -g root /opt/trustscf
chown root:root /opt/trustscf
chmod 755 /opt/trustscf
install -d -o "$APP_USER" -g "$APP_USER" /opt/trustscf/data
install -d -m 700 -o "$APP_USER" -g "$APP_USER" /opt/trustscf/backup

# Restricted entry: trustscf may run exactly one root-owned script through sudo.
# The script only runs allow-listed make targets from a root-owned checkout of
# main (/opt/trustscf/deploy), so the agent cannot change what root executes.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
install -m 0755 -o root -g root "$SCRIPT_DIR/trustscf-deps" /usr/local/sbin/trustscf-deps
SUDOERS_TMP="$(mktemp)"
printf '%s ALL=(root) NOPASSWD: /usr/local/sbin/trustscf-deps\n' "$APP_USER" > "$SUDOERS_TMP"
visudo -cf "$SUDOERS_TMP" >/dev/null
install -m 0440 -o root -g root "$SUDOERS_TMP" /etc/sudoers.d/trustscf-deps
rm -f -- "$SUDOERS_TMP"
cat > /etc/cron.d/trustscf-backup <<'CRON'
# Daily dev data backup (T005), 03:30 UTC
30 3 * * * root /usr/local/sbin/trustscf-deps backup >> /opt/trustscf/backup/backup.log 2>&1
CRON
chmod 644 /etc/cron.d/trustscf-backup

log "5/7 sshd: key only"
# sshd keeps the FIRST value it reads, and drop-ins load in lexical order.
# Some images ship 00-enable-password.conf, so sort before it with "00-0-".
rm -f /etc/ssh/sshd_config.d/00-trustscf.conf
cat > /etc/ssh/sshd_config.d/00-0-trustscf.conf <<'CONF'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin prohibit-password
MaxAuthTries 3
CONF
sshd -t
systemctl reload ssh
if ! sshd -T | grep -qx 'passwordauthentication no'; then
  echo "password login is still enabled; check /etc/ssh/sshd_config.d/" >&2
  exit 1
fi

log "6/7 firewall: only 22 inbound"
ufw default deny incoming
ufw default allow outgoing
ufw allow 22/tcp
ufw --force enable

log "7/7 fail2ban for sshd"
cat > /etc/fail2ban/jail.d/sshd.local <<'CONF'
[sshd]
enabled = true
maxretry = 5
findtime = 10m
bantime = 1h
CONF
systemctl enable --now fail2ban
systemctl restart fail2ban

log "done"
docker --version
docker compose version
free -h
swapon --show
echo "NOTE: Docker-published ports bypass ufw. Always bind 127.0.0.1 in compose files."
