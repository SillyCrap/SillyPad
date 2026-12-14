# SillyPad Handheld

Turns a **Steam Deck** (or a **ROG Ally X** / other Windows handheld) into a controller for a PC running
SillyPad Bridge, just like the SillyPad phone app. Every phone and handheld is its own player, so the
whole family can join the same game.

## Steam Deck
1. Download `SillyPadHandheld-SteamDeck.tar.gz` from the release, in **Desktop Mode**.
2. Extract it, open a terminal (Konsole) in that folder and run `bash install_steamdeck.sh` once.
3. Back in **Game Mode**, start **SillyPadHandheld** from your library.
4. Pick your PC and press **A**. The PC asks once to allow the Deck; then the Deck shows its player number.

If the buttons don't reach the PC, set SillyPadHandheld's controller layout to **Gamepad** in Steam.

## ROG Ally X (Windows)
Run `SillyPadHandheld.exe`.

## Using it
- **It never controls the PC on its own.** It opens to a menu of the PCs it found; pick one with the d-pad
  and press **A** to start controlling. Until then nothing is sent, so playing a game on the Deck itself is safe.
- While controlling, the Deck's sticks, buttons, triggers and d-pad are that player's Xbox controller on the
  PC; rumble comes back. Leaving the app (Steam button, overlay, another game) lets go of everything.
- **Hold View + Menu** (1.5 s) to stop controlling and go back to the menu. Hold them again in the menu to quit.
- **Player order**: on the PC, the SillyPad Bridge tray menu → *Player order* → *Make player N*.

## Coming next
Trackpads and gyro as the PC's mouse, and the PC's second screen on the handheld's display.

## For developers
`handheld_core.py` is the protocol (no pygame, tested by `test_handheld.py` against the real bridge);
`sillypad_handheld.py` is the screen and the controller (pygame / SDL).
