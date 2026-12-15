# SillyPad Handheld

Turns a **Steam Deck** (or a **ROG Ally X** / other Windows handheld) into a controller for a PC running
SillyPad Bridge, just like the SillyPad phone app. Every phone and handheld is its own player, so the
whole family can join the same game.

## Steam Deck
1. In **Desktop Mode**, download `SillyPadHandheld-SteamDeck.tar.gz` from the release and extract it
   (right-click it in Dolphin > *Extract* > *Extract archive here*).
2. Open the extracted folder and double-click **Install SillyPad Handheld** (say *Execute* / *Continue* if KDE asks).
   A window says when it's done. It's now in your Steam library and in the app menu under *Games*.
3. Back in **Game Mode**, start **SillyPadHandheld** from your library.

It's one ready-made program (nothing to download on the Deck). To remove it: app menu > *Uninstall SillyPad Handheld*.
If it ever won't start, the reason is in `~/SillyPadHandheld/handheld.log` (and a window says so in Desktop Mode).
4. Pick your PC and press **A**. The PC asks once to allow the Deck; then the Deck shows its player number.

For the **trackpad as the PC's mouse**, set SillyPadHandheld's controller layout in Steam to
**Gamepad with Mouse Trackpad**: the right trackpad moves the PC's pointer and pressing it clicks
(scrolling works too if you map the left trackpad to the scroll wheel). If the buttons don't reach the PC
at all, pick that layout (or plain **Gamepad**).

## ROG Ally X (Windows)
Run `SillyPadHandheld.exe`.

## The buttons down the side
Everything can be done by tapping the big buttons on the right of the screen (no button combos to remember):
**Connect** / **Stop controlling**, **PC screen**, **Gyro mouse**, **Update** and **Quit**. You can also tap a PC's
name in the list to connect to it.

## Updating
Tap **Check for update** (it checks by itself when it starts, too). When there's a newer SillyPad release the
button turns orange (**Update now!**): tap it and it downloads the new version, swaps it in and restarts.
No Desktop Mode needed. (This arrives with 2.4.1: from 2.4.0 install 2.4.1 the usual way once.)

## Using it
- **It never controls the PC on its own.** It opens to a menu of the PCs it found; pick one with the d-pad
  and press **A** to start controlling. Until then nothing is sent, so playing a game on the Deck itself is safe.
- While controlling, the Deck's sticks, buttons, triggers and d-pad are that player's Xbox controller on the
  PC; rumble comes back. The right trackpad is the PC's mouse (see the layout tip above). Leaving the app (Steam button, overlay, another game) lets go of everything.
- Tap **Stop controlling** on the right (or hold View + Menu for 1.5 s) to go back to the menu. **Quit** closes it.
- **Player order**: on the PC, the SillyPad Bridge tray menu → *Player order* → *Make player N*.

## Second screen
While controlling, tap **PC screen** on the right, choose **Whole window / Top half / Bottom half**
(the bottom half is a DS emulator's touch screen) and tap a window: it fills the handheld's display, and
touching it clicks and drags there on the PC. The controls keep working as the controller meanwhile.
Tap **X** to close it.

## Gyro mouse
Tilt the handheld to move the PC's pointer, like a Wii remote. Two ways, use whichever works on yours:

- **Click both sticks in (L3 + R3)** while controlling to turn the app's own gyro mouse on or off
  ("Gyro mouse ON" shows at the top). Turn left/right to move across, tip the top back/forward to move up/down.
  This reads the gyro directly where SDL can see one. If it says *No gyro here*, use Steam's instead:
- **Steam's gyro:** Steam button → *Controller settings* for SillyPad Handheld → *Gyro behavior* → **As Mouse**
  (choose *Gyro activation: while touching the right trackpad* to aim only while your thumb rests there).
  On a ROG Ally, Armoury Crate SE's *Gyro → Mouse* does the same. Either way it arrives as mouse movement,
  which the app sends on to the PC just like the trackpad.

Note: the L3 + R3 click also reaches the PC's game as a click of both sticks.

## For developers
`handheld_core.py` (controller) and `handheld_screen.py` (second screen) are the protocol, `handheld_gyro.py` the gyro mouse (no pygame,
tested by `test_handheld.py` against the real bridge); `sillypad_handheld.py` is the app (pygame / SDL).
