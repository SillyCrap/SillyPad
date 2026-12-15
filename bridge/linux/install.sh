#!/bin/bash
# SillyPad Bridge installer for Steam Deck (SteamOS) and other Linux PCs.
# Installs the bridge as a background service that starts automatically, Gaming Mode included.
# Steam Deck: run from Desktop Mode in Konsole:   bash install.sh
# (sudo needs a password; if you never set one, run `passwd` first.)
set -euo pipefail

if [ "$EUID" -ne 0 ]; then exec sudo bash "$0" "$@"; fi

HERE="$(cd "$(dirname "$0")" && pwd)"
TARGET_USER="${SUDO_USER:-deck}"
HOME_DIR="$(getent passwd "$TARGET_USER" | cut -d: -f6)"
DEST="$HOME_DIR/.local/share/sillypad"          # in the home folder: survives SteamOS updates

# The app was called PhonePad before: remove that older bridge so it can't hold the network port.
if [ -f /etc/systemd/system/phonepad-bridge.service ]; then
  systemctl disable --now phonepad-bridge.service 2>/dev/null || true
  rm -f /etc/systemd/system/phonepad-bridge.service /etc/modules-load.d/phonepad-uinput.conf
  rm -rf "$HOME_DIR/.local/share/phonepad"
fi

# Stop every older bridge first: the service, and any copy started by hand (it would hold the network port,
# and the phone would keep finding the old version).
systemctl stop sillypad-bridge.service 2>/dev/null || true
pkill -f "sillypad_bridge_linux.py|phonepad_bridge_linux.py" 2>/dev/null || true
sleep 1
pkill -9 -f "sillypad_bridge_linux.py|phonepad_bridge_linux.py" 2>/dev/null || true

install -d -o "$TARGET_USER" "$DEST"
install -m 755 -o "$TARGET_USER" "$HERE/sillypad_bridge_linux.py" "$DEST/sillypad_bridge_linux.py"
install -m 644 -o "$TARGET_USER" "$HERE/sillypad_net.py" "$DEST/sillypad_net.py"
install -m 644 -o "$TARGET_USER" "$HERE/sillypad_install.py" "$DEST/sillypad_install.py"

# Make sure the virtual-device driver loads at boot.
echo uinput > /etc/modules-load.d/sillypad-uinput.conf
modprobe uinput || true

cat > /etc/systemd/system/sillypad-bridge.service <<UNIT
[Unit]
Description=SillyPad Bridge (virtual Xbox controller + rumble for SillyPad)
After=bluetooth.target systemd-modules-load.service
Wants=bluetooth.target
# Never stop retrying, however many times it has to restart (e.g. during a slow boot).
StartLimitIntervalSec=0

[Service]
ExecStart=/usr/bin/python3 $DEST/sillypad_bridge_linux.py
# Bass rumble listens to this user's audio session
Environment=SILLYPAD_USER=$TARGET_USER
Restart=always
RestartSec=2
# Input forwarding gets priority over background work, for low latency.
Nice=-10

[Install]
WantedBy=multi-user.target
UNIT

systemctl enable bluetooth.service 2>/dev/null || true
systemctl daemon-reload
systemctl enable sillypad-bridge.service
systemctl restart sillypad-bridge.service

# Check the new one is the one running (it answers on a local port with its version)
WANT="$(sed -n 's/^VERSION = "\(.*\)"/\1/p' "$DEST/sillypad_net.py")"
GOT=""
for _ in $(seq 1 15); do
  GOT="$(python3 -c 'import sys; sys.path.insert(0, sys.argv[1]); import sillypad_install as i; print(i.running_version() or "")' "$DEST" 2>/dev/null || true)"
  [ "$GOT" = "$WANT" ] && break
  sleep 1
done
echo
if [ "$GOT" = "$WANT" ]; then
  echo "SillyPad Bridge $GOT installed and running."
else
  echo "SillyPad Bridge $WANT is installed, but it isn't answering yet (running: ${GOT:-nothing})."
  echo "Restart the Deck; if the phone still shows an old version, see:  journalctl -u sillypad-bridge -n 50"
fi
echo "It now starts automatically every time the Deck boots, straight into Gaming Mode:"
echo "you never need Desktop Mode for it again. Updates to SteamOS keep it installed."
echo
echo "Next: pair the phone (Steam > Settings > Bluetooth, with SillyPad's 'Pair a new PC' open)."
echo "After the first connection the phone reconnects by itself, even after a reboot."
echo "Status:  systemctl status sillypad-bridge      Logs:  journalctl -u sillypad-bridge -f"
