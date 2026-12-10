#!/bin/bash
# PhonePad Bridge installer for Steam Deck (SteamOS) and other Linux PCs.
# Installs the bridge as a background service that starts automatically, Gaming Mode included.
# Steam Deck: run from Desktop Mode in Konsole:   bash install.sh
# (sudo needs a password; if you never set one, run `passwd` first.)
set -euo pipefail

if [ "$EUID" -ne 0 ]; then exec sudo bash "$0" "$@"; fi

HERE="$(cd "$(dirname "$0")" && pwd)"
TARGET_USER="${SUDO_USER:-deck}"
HOME_DIR="$(getent passwd "$TARGET_USER" | cut -d: -f6)"
DEST="$HOME_DIR/.local/share/phonepad"          # in the home folder: survives SteamOS updates

install -d -o "$TARGET_USER" "$DEST"
install -m 755 -o "$TARGET_USER" "$HERE/phonepad_bridge_linux.py" "$DEST/phonepad_bridge_linux.py"

# Make sure the virtual-device driver loads at boot.
echo uinput > /etc/modules-load.d/phonepad-uinput.conf
modprobe uinput || true

cat > /etc/systemd/system/phonepad-bridge.service <<UNIT
[Unit]
Description=PhonePad Bridge (virtual Xbox controller + rumble for PhonePad)
After=bluetooth.target

[Service]
ExecStart=/usr/bin/python3 $DEST/phonepad_bridge_linux.py
Restart=always
RestartSec=2
# Input forwarding gets priority over background work, for low latency.
Nice=-10

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable --now phonepad-bridge.service

echo
echo "PhonePad Bridge installed and running."
echo "Connect PhonePad to this device over Bluetooth; Steam will see an Xbox 360 controller."
echo "Status:  systemctl status phonepad-bridge      Logs:  journalctl -u phonepad-bridge -f"
