#!/usr/bin/env bash
set -euo pipefail
sudo apt-get install -y samba >/dev/null
sudo systemctl stop smbd nmbd || true
sudo useradd -M -s /usr/sbin/nologin bhtest
password=$(openssl rand -hex 18)
echo "::add-mask::$password"
printf '%s\n%s\n' "$password" "$password" | sudo smbpasswd -s -a bhtest
printf %s "$password" > app/src/androidTest/assets/test-share-password
sudo install -d -o bhtest -g bhtest /tmp/bh-share
sudo install -d -o bhtest -g bhtest '/tmp/bh-share/Trips 2026'
sudo install -m 0600 -o bhtest -g bhtest app/src/androidTest/assets/bunny/avc.mp4 '/tmp/bh-share/Trips 2026/Test film.mp4'
sudo install -m 0600 -o bhtest -g bhtest app/src/androidTest/assets/bunny/avc.mp4 '/tmp/bh-share/Trips 2026/Second.mp4'
sudo install -m 0600 -o bhtest -g bhtest /dev/null '/tmp/bh-share/Trips 2026/Boundary.mp4'
sudo truncate -s 524288 '/tmp/bh-share/Trips 2026/Boundary.mp4'
cat > /tmp/bh-smb.conf <<'CONF'
[global]
interfaces = lo
bind interfaces only = yes
smb ports = 1445
server min protocol = SMB2_10
server signing = mandatory
map to guest = Never
[Videos]
path = /tmp/bh-share
valid users = bhtest
read only = no
CONF
sudo smbd -D -s /tmp/bh-smb.conf
