#!/usr/bin/env bash
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$SCRIPT_DIR/../.." && pwd)"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
STATE_DIR="${HOME}/.local/share/masach/private-hub"

if [[ ! -f "$STATE_DIR/config.json" ]]; then
  echo "missing $STATE_DIR/config.json; run private_hub.py init-config first" >&2
  exit 1
fi

install -d -m 700 "$STATE_DIR"
install -d -m 755 "$UNIT_DIR"
for unit in masach-private-hub.service masach-private-hub-cert.service masach-private-hub-cert.timer; do
  sed "s|@REPO@|$REPO|g" "$SCRIPT_DIR/systemd/$unit" > "$UNIT_DIR/$unit.tmp"
  chmod 0644 "$UNIT_DIR/$unit.tmp"
  mv "$UNIT_DIR/$unit.tmp" "$UNIT_DIR/$unit"
done

systemctl --user daemon-reload
systemctl --user enable --now masach-private-hub.service masach-private-hub-cert.timer
systemctl --user --no-pager status masach-private-hub.service | head -12
