#!/usr/bin/env bash
# 강원 먹거리 이음 — 리눅스 설치 (Ubuntu/Debian, systemd)
set -e
cd "$(dirname "$0")"; DIR="$(pwd)"
if ! command -v node >/dev/null || [ "$(node -p 'process.versions.node.split(".")[0]')" -lt 26 ]; then
  echo "Node.js 26 LTS 가 필요합니다(보안지원 2029.4.30까지). 예) Rocky Linux: curl -fsSL https://rpm.nodesource.com/setup_26.x | sudo bash - && sudo dnf install -y nodejs / Ubuntu: curl -fsSL https://deb.nodesource.com/setup_26.x | sudo -E bash - && sudo apt-get install -y nodejs"; exit 1; fi
[ -f .env ] || cp .env.example .env
mkdir -p storage && chmod 700 storage
sudo tee /etc/systemd/system/gwfood.service >/dev/null <<UNIT
[Unit]
Description=강원 먹거리 이음 서버
After=network.target
[Service]
WorkingDirectory=$DIR
ExecStart=$(command -v node) $DIR/server/server.js
Restart=always
User=$(id -un)
[Install]
WantedBy=multi-user.target
UNIT
sudo systemctl daemon-reload && sudo systemctl enable --now gwfood
sleep 2; sudo journalctl -u gwfood -n 5 --no-pager
echo "설치 완료 · 상태: sudo systemctl status gwfood · 로그: sudo journalctl -u gwfood -f"
