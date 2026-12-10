#!/bin/bash
# Removes the PhonePad Bridge service.
set -euo pipefail
if [ "$EUID" -ne 0 ]; then exec sudo bash "$0" "$@"; fi
TARGET_USER="${SUDO_USER:-deck}"
HOME_DIR="$(getent passwd "$TARGET_USER" | cut -d: -f6)"
systemctl disable --now phonepad-bridge.service 2>/dev/null || true
rm -f /etc/systemd/system/phonepad-bridge.service /etc/modules-load.d/phonepad-uinput.conf
rm -rf "$HOME_DIR/.local/share/phonepad"
systemctl daemon-reload
echo "PhonePad Bridge removed."
