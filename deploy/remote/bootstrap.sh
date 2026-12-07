#!/usr/bin/env bash
# TrustSCF remote host bootstrap (T014).
# Target: Ubuntu 22.04, run ONCE as root over SSH *after* key login works:
#   ssh -i ~/.ssh/trustscf_aliyun root@<host> 'bash -s' < deploy/remote/bootstrap.sh
# Optional env: REGISTRY_MIRROR=https://<id>.mirror.aliyuncs.com
# Idempotent: safe to re-run.
set -euo pipefail

APP_USER=trustscf
SWAP_SIZE=2G
REGISTRY_MIRROR="${REGISTRY_MIRROR:-}"

log() { printf '\n==> %s\n' "$*"; }

[[ $EUID -eq 0 ]] || { echo "run as root" >&2; exit 1; }

# Safety: refuse to disable password login unless root already has a key.
if [[ ! -s /root/.ssh/authorized_keys ]]; then
  echo "/root/.ssh/authorized_keys is empty; set up key login first" >&2
  exit 1
fi

log "1/7 packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get install -y ca-certificates curl gnupg ufw fail2ban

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

log "3/7 docker (Aliyun mirror of docker-ce)"
if ! command -v docker >/dev/null; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://mirrors.aliyun.com/docker-ce/linux/ubuntu/gpg \
    | gpg --dearmor -o /etc/apt/keyrings/docker.gpg
  chmod a+r /etc/apt/keyrings/docker.gpg
  echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.gpg] https://mirrors.aliyun.com/docker-ce/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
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

log "4/7 app user ${APP_USER} (docker group, no sudo)"
id "$APP_USER" >/dev/null 2>&1 || useradd -m -s /bin/bash "$APP_USER"
usermod -aG docker "$APP_USER"
install -d -m 700 -o "$APP_USER" -g "$APP_USER" "/home/$APP_USER/.ssh"
install -m 600 -o "$APP_USER" -g "$APP_USER" /root/.ssh/authorized_keys "/home/$APP_USER/.ssh/authorized_keys"
install -d -o "$APP_USER" -g "$APP_USER" /opt/trustscf /opt/trustscf/data /opt/trustscf/backup

log "5/7 sshd: key only"
cat > /etc/ssh/sshd_config.d/00-trustscf.conf <<'CONF'
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin prohibit-password
MaxAuthTries 3
CONF
sshd -t
systemctl reload ssh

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
