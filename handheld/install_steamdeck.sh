#!/bin/bash
# SillyPad Handheld for the Steam Deck: turns the Deck into a controller for your PC (SillyPad Bridge).
# Run once, in Desktop Mode, from the folder you extracted:   bash install_steamdeck.sh
# Then play from Game Mode: it's in your library as "SillyPadHandheld".
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="$HOME/SillyPadHandheld"
echo "Installing SillyPad Handheld to $DEST ..."
mkdir -p "$DEST"
cp "$HERE/handheld_core.py" "$HERE/handheld_gyro.py" "$HERE/handheld_screen.py" "$HERE/sillypad_handheld.py" "$DEST/"

# its own little Python with pygame (SteamOS's system files stay untouched)
if ! python3 -m venv "$DEST/venv" 2>/dev/null; then
    python3 -m venv --without-pip "$DEST/venv"
    curl -fsSL https://bootstrap.pypa.io/get-pip.py -o "$DEST/get-pip.py"
    "$DEST/venv/bin/python" "$DEST/get-pip.py" --quiet
fi
"$DEST/venv/bin/python" -m pip install --quiet --upgrade pygame

cat > "$DEST/SillyPadHandheld.sh" <<EOS
#!/bin/bash
exec "$DEST/venv/bin/python" "$DEST/sillypad_handheld.py" "\$@"
EOS
chmod +x "$DEST/SillyPadHandheld.sh"

mkdir -p "$HOME/.local/share/applications"
cat > "$HOME/.local/share/applications/sillypad-handheld.desktop" <<EOS
[Desktop Entry]
Name=SillyPad Handheld
Comment=Use this Steam Deck as a controller for your PC
Exec=$DEST/SillyPadHandheld.sh
Type=Application
Categories=Game;
EOS

if command -v steamos-add-to-steam >/dev/null 2>&1; then
    steamos-add-to-steam "$DEST/SillyPadHandheld.sh" && echo "Added to your Steam library."
else
    echo "Add it to Steam: Steam > Games > Add a Non-Steam Game to My Library > SillyPad Handheld."
fi
echo
echo "Done. In Game Mode, start SillyPadHandheld from your library."
echo "(If the buttons don't reach the PC, set its controller layout to 'Gamepad' in Steam.)"
