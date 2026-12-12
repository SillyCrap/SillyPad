#!/bin/bash
# Removes the SillyPad Bridge service.
set -euo pipefail
if [ "$EUID" -ne 0 ]; then exec sudo bash "$0" "$@"; fi
TARGET_USER="${SUDO_USER:-deck}"
HOME_DIR="$(getent passwd "$TARGET_USER" | cut -d: -f6)"
systemctl disable --now sillypad-bridge.service 2>/dev/null || true
rm -f /etc/systemd/system/sillypad-bridge.service /etc/modules-load.d/sillypad-uinput.conf
rm -rf "$HOME_DIR/.local/share/sillypad"
systemctl daemon-reload
echo "SillyPad Bridge removed."
