#!/bin/bash
# One-file setup for a fresh Ubuntu server. Safe to run again.
#   sudo bash setup.sh owner/tiles-repo
# The tiles repo must be a public GitHub repo that you can add a deploy key to.
set -euo pipefail

if [ "$(id -u)" -ne 0 ]; then
    echo "Run this as root: sudo bash setup.sh"
    exit 1
fi

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/cmap"
TILES_DIR="$APP_DIR/tiles"
KEY="/root/.ssh/cmap_tiles"
PORT=5000

REPO="${1:-}"
if [ -z "$REPO" ] && [ -d "$TILES_DIR/.git" ]; then
    REPO=$(git -C "$TILES_DIR" remote get-url origin | sed -E 's#^.*github\.com[:/]##; s#\.git$##')
fi
if [ -z "$REPO" ]; then
    read -rp "Tiles repo (owner/name): " REPO
fi

echo "== Installing packages"
apt-get update
apt-get install -y git openssh-client python3 python3-venv

echo "== Installing Python libraries"
[ -x "$APP_DIR/venv/bin/python" ] || python3 -m venv "$APP_DIR/venv"
"$APP_DIR/venv/bin/pip" install -q fastapi uvicorn pillow

echo "== Setting up GitHub access"
mkdir -p /root/.ssh
chmod 700 /root/.ssh
[ -f "$KEY" ] || ssh-keygen -t ed25519 -f "$KEY" -N "" -C cmap-tiles
export GIT_SSH_COMMAND="ssh -i $KEY -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new"
URL="git@github.com:$REPO.git"

# A push dry run from a throwaway repo succeeds only if the key has write access
PROBE=$(mktemp -d)
git -C "$PROBE" init -q
git -C "$PROBE" -c user.name=cmap -c user.email=cmap@localhost commit -q --allow-empty -m probe
until git -C "$PROBE" push -q --dry-run "$URL" HEAD:refs/heads/cmap-probe; do
    echo
    echo "Add this key at https://github.com/$REPO/settings/keys"
    echo "Tick 'Allow write access':"
    echo
    cat "$KEY.pub"
    echo
    read -rp "Press Enter once added (Ctrl+C to quit)... "
done
rm -rf "$PROBE"

echo "== Preparing tiles"
[ -d "$TILES_DIR/.git" ] || git clone "$URL" "$TILES_DIR"
git -C "$TILES_DIR" remote set-url origin "$URL"
git -C "$TILES_DIR" config core.sshCommand "$GIT_SSH_COMMAND"
git -C "$TILES_DIR" config user.name "cmap server"
git -C "$TILES_DIR" config user.email "cmap@localhost"
if ! git -C "$TILES_DIR" rev-parse -q --verify HEAD >/dev/null; then
    git -C "$TILES_DIR" checkout -q -B main
    echo "[]" > "$TILES_DIR/players.json"
    git -C "$TILES_DIR" add players.json
    git -C "$TILES_DIR" commit -q -m "initial commit"
    git -C "$TILES_DIR" push -q -u origin main
fi

echo "== Installing services"
for name in app runner; do
    cat > "/etc/systemd/system/cmap-$name.service" <<EOF
[Unit]
Description=cmap $name
After=network-online.target
Wants=network-online.target

[Service]
WorkingDirectory=$APP_DIR
ExecStart="$APP_DIR/venv/bin/python" $name.py
Environment=PYTHONUNBUFFERED=1
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF
done
systemctl daemon-reload
systemctl enable cmap-app cmap-runner
systemctl restart cmap-app cmap-runner

if command -v ufw >/dev/null; then
    ufw allow "$PORT/tcp"
fi

sleep 3
systemctl is-active cmap-app cmap-runner
echo
echo "Done: http://$(hostname -I | awk '{print $1}'):$PORT"
echo "Logs: journalctl -u cmap-app -u cmap-runner -f"
