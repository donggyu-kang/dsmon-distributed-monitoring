#!/bin/sh
# Run once on EVERY VM (Ubuntu 22.04/24.04) as a sudo-capable user:  sh deploy/multi-vm/setup-vm.sh
# Installs Docker Engine + compose plugin, installs node-fault.sh to /opt/dsmon, enables time sync.
set -eu
if ! command -v docker >/dev/null 2>&1; then
  curl -fsSL https://get.docker.com | sudo sh
fi
sudo usermod -aG docker "$USER" || true
sudo systemctl enable --now docker
sudo timedatectl set-ntp true || true          # incident times of different VMs are compared
sudo install -d /opt/dsmon
sudo install -m 0755 "$(dirname "$0")/node-fault.sh" /opt/dsmon/node-fault.sh
echo "cgroup: $(stat -fc %T /sys/fs/cgroup)   (cgroup2fs expected)"
docker --version; docker compose version
echo "done. log out and back in once so the docker group applies."
