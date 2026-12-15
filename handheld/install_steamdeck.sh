#!/bin/bash
# SillyPad Handheld for the Steam Deck: turns the Deck into a controller for your PC (SillyPad Bridge).
# In Desktop Mode, double-click "Install SillyPad Handheld" in the extracted folder (or run: bash install_steamdeck.sh).
# It adds SillyPad Handheld to your Steam library and the app menu. Then play from Game Mode.
#   bash install_steamdeck.sh --uninstall    takes it off again
HERE="$(cd "$(dirname "$0")" && pwd)"
DEST="$HOME/SillyPadHandheld"
LOG="$DEST/install.log"
APPS="$HOME/.local/share/applications"
mkdir -p "$DEST"

say() {        # a window on the desktop when there is one, the terminal otherwise
    echo "$2"
    if command -v kdialog >/dev/null 2>&1; then kdialog --title "SillyPad Handheld" "--$1" "$2" 2>/dev/null
    elif command -v zenity >/dev/null 2>&1; then zenity "--$([ "$1" = error ] && echo error || echo info)" --title "SillyPad Handheld" --text "$2" 2>/dev/null
    fi
}

if [ "$1" = "--uninstall" ]; then
    pkill -f "$DEST/SillyPadHandheld" 2>/dev/null
    rm -f "$APPS/sillypad-handheld.desktop" "$APPS/sillypad-handheld-uninstall.desktop"
    rm -rf "$DEST"
    say msgbox "SillyPad Handheld is uninstalled.

If it's still in your Steam library, remove it there: right-click it > Manage > Remove non-Steam game."
    exit 0
fi

exec > >(tee "$LOG") 2>&1
echo "Installing SillyPad Handheld to $DEST ..."
pkill -f "$DEST/SillyPadHandheld" 2>/dev/null

if [ -f "$HERE/SillyPadHandheld" ]; then
    # the ready-made program: Python and pygame are inside it, nothing else to fetch
    cp -f "$HERE/SillyPadHandheld" "$DEST/SillyPadHandheld.bin" && chmod +x "$DEST/SillyPadHandheld.bin" || {
        say error "Couldn't copy SillyPad Handheld into $DEST. Is the Deck's storage full?"; exit 1; }
    RUN="\"$DEST/SillyPadHandheld.bin\""
else
    # from the source files: its own little Python with pygame (SteamOS's system files stay untouched)
    cp "$HERE/handheld_core.py" "$HERE/handheld_gyro.py" "$HERE/handheld_screen.py" "$HERE/sillypad_handheld.py" "$DEST/"
    if ! python3 -m venv "$DEST/venv"; then
        python3 -m venv --without-pip "$DEST/venv" && curl -fsSL https://bootstrap.pypa.io/get-pip.py -o "$DEST/get-pip.py" \
            && "$DEST/venv/bin/python" "$DEST/get-pip.py" --quiet
    fi
    "$DEST/venv/bin/python" -m pip install --quiet --upgrade pygame || {
        say error "Couldn't download pygame (is the Deck online?). Details: $LOG"; exit 1; }
    RUN="\"$DEST/venv/bin/python\" \"$DEST/sillypad_handheld.py\""
fi
cp -f "$HERE/icon.png" "$DEST/icon.png" 2>/dev/null
cp -f "$HERE/install_steamdeck.sh" "$DEST/install_steamdeck.sh" 2>/dev/null

cat > "$DEST/SillyPadHandheld" <<EOS
#!/bin/bash
# Started from Steam (Game Mode) or the app menu. Anything it prints goes to the log.
exec $RUN "\$@" >> "$DEST/handheld.log" 2>&1
EOS
chmod +x "$DEST/SillyPadHandheld"

mkdir -p "$APPS"
cat > "$APPS/sillypad-handheld.desktop" <<EOS
[Desktop Entry]
Name=SillyPad Handheld
Comment=Use this Steam Deck as a controller for your PC
Exec="$DEST/SillyPadHandheld" --window
Icon=$DEST/icon.png
Terminal=false
Type=Application
Categories=Game;
EOS
cat > "$APPS/sillypad-handheld-uninstall.desktop" <<EOS
[Desktop Entry]
Name=Uninstall SillyPad Handheld
Exec=bash "$DEST/install_steamdeck.sh" --uninstall
Icon=$DEST/icon.png
Terminal=false
Type=Application
Categories=Settings;
EOS
command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$APPS" 2>/dev/null

STEAM_NOTE=""
if command -v steamos-add-to-steam >/dev/null 2>&1 && steamos-add-to-steam "$DEST/SillyPadHandheld"; then
    STEAM_NOTE="It's in your Steam library now (Steam may ask you to confirm). Back in Game Mode, start SillyPadHandheld from the library."
else
    STEAM_NOTE="To play it from Game Mode, add it to Steam: open Steam > Games > Add a Non-Steam Game > tick SillyPad Handheld."
fi
say msgbox "SillyPad Handheld is installed.

$STEAM_NOTE

You can also start it from the app menu (Games) right here in Desktop Mode.
If the buttons don't reach the PC, set its controller layout to 'Gamepad' in Steam."
