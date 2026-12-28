# SillyPad

Turns an Android phone (held in landscape) into a **Bluetooth keyboard + mouse + gamepad** for your PC,
and acts as the **middle man for your controller** (e.g. a GameSir).

```
 GameSir ──Bluetooth──▶ Phone (SillyPad) ──Bluetooth──▶ PC
                       remaps, profiles,          sees: keyboard, mouse, gamepad
                       touchpad, keyboard
```

The controller pairs **only with the phone** and never talks to the PC directly.
The phone translates it using your current profile and passes the result to the PC.
Nothing needs to be installed on the PC.

Requires Android 9+ and a phone that supports "Bluetooth HID Device" mode (most Pixels and Samsungs do).

## Connecting: Wi-Fi mode (recommended, works with every phone)
Many phones, including some OnePlus models, block the Bluetooth keyboard/mouse feature.
**Wi-Fi mode works on every phone.** SillyPad sends your input to the free **SillyPad Bridge** on the PC or Steam Deck,
and the Bridge creates the keyboard, mouse and virtual controller there (with rumble back to the phone).

Use it anywhere, with no router or internet needed:
- **Home Wi-Fi:** phone and PC on the same network.
- **Phone hotspot:** turn on the phone's hotspot and connect the PC / Steam Deck to it.
- **USB tethering:** plug the phone into the PC and turn on USB tethering. This has the lowest latency.

SillyPad finds the Bridge by itself on any of these (menu → Connect to PC). The first time, approve the phone:
Windows asks with a pop-up, and the Steam Deck accepts new phones during the first 10 minutes after it starts.
Approved phones are remembered.

**Mobile data:** SillyPad's own traffic never leaves the phone and PC, so it doesn't use data or hotspot allowance.
But a PC on your hotspot may also use it for internet (updates, Steam downloads), and *that* counts.
Turn off mobile data while playing, or mark the hotspot as a metered connection on Windows.

Bluetooth mode (no PC software, on phones that allow it) is still available: menu → Connect to PC → Use Bluetooth instead.

## Download
Get **SillyPad.apk** (phone) and, optionally, **SillyPadBridge.exe** (Windows) or **SillyPadBridge-SteamDeck.tar.gz** (Steam Deck / Linux) for in-game rumble, from this repo's
**Releases** page. Every push also builds both: open the **Actions** tab → latest run → **Artifacts**.

## New in 2.0: a real silly pad

### Pets: Stiffles the Goat and Larry the Llama (2.1: Pet World)
Cardboard rag-doll pets with a little AI brain, in 2.5D papercraft: every piece is a cardboard slab with depth, so they
turn round in 3D (edge-on halfway) and twirl like tossed cards when you fling them. Find them under **menu → Pets**.
- **Pet World** is a layout of its own: a grassy meadow with just the pets. Tap them, **stroke their heads** (they love it),
  poke their butts (they fart), **hold one to pick it up and fling it**, drop **treats** and throw a **ball**, and watch the
  two of them play, nuzzle, race for snacks and head-butt each other.
- **Pets on other layouts** (off by default): they hang out on top of your keyboard and touchpad. Taps go straight through them.
- **Floaty gravity**: moon-like drifting. On other layouts a floaty pet sometimes drifts right off the screen; its head then
  pops up by the keys asking for help (a certain paperclip comes to mind). Tap the head and it floats back.
- **Tilt** the phone and they fall that way. Game **rumble** startles them, **bass** makes them dance, **shaking** makes them dizzy,
  your **controller** makes them bounce, and **mashing** a button makes them head-butt that side of the screen.
- Left alone they wander, sniff, scratch, stretch, yawn, nap, get the zoomies, roll over, lick the screen or sulk,
  depending on their needs (energy, boredom, affection, annoyance, curiosity) and personality: Stiffles is chaos,
  Larry ("Speed Scoot", hence the cape and goggles) is the fast one, cool-headed but holds a grudge. They remember how you treat them.
- All their noises are synthesized in the app. `store/make_buddies.py` cuts new art into puppet pieces.

### Second screen (Windows Bridge 2.0)
Show a PC window on the phone and touch it: made for DS emulators. Pick the **Second screen** layout (or turn on
*Second screen* in any layout), tap **Source**, pick the emulator window and **Bottom half**. Your taps become mouse
clicks and drags there, and your controller plays as usual. The picture uses its own connection, so it never slows
down your input, and it drops frames rather than lag behind on a slow network.

## Screen layout (landscape)

No menu bar takes up space. The whole screen is touchpad and keyboard, plus a slim **handle** on the edge (▌):

```
┌──────────────────────────────────────────────────────────────────────────────┐
│ ┌──────┐ ┌───────────────────────────────────────────────────────┐ ┌──────┐  │
│ │ Left │ │                 touchpad          [Esc]  [Map]        │ │Right │ ▌│ ◀ menu handle
│ │click │ │   tap = left click · hold = right click   [Tab]  [Inv]│ │click │  │
│ └──────┘ └───────────────────────────────────────────────────────┘ └──────┘  │
│ Esc 1 2 3 4 5 6 7 8 9 0 - = ⌫                                                 │
│ Tab q w e r t y u i o p [ ] \           full keyboard docked at the bottom    │
│ Caps a s d f g h j k l ; ' Enter                                              │
│ Shift z x c v b n m , . / Shift ↑                                             │
│ Ctrl Win Alt [   Space   ] Fn ← ↓ →                                           │
└──────────────────────────────────────────────────────────────────────────────┘
```

### The menu
The **Menu** button sits in the strip beside the camera, under the scroll wheel (left edge on phones without a cutout).
Its dot turns green while a PC is connected. The menu shows your connection at the top (tap **Change** to switch),
then layouts, this layout's options, mouse and controller, look and feel, sharing and advanced settings.

### Clicking
- **Left click / Right click bars** sit on either side of the pad, under your thumbs.
  Hold one and move on the pad to drag.
- On the pad: **tap = left click**, **press and hold still = right click** (the phone buzzes).
- Two-finger drag = scroll. **Pinch = zoom** (Ctrl + scroll). Two-finger tap = right click. Three-finger tap = middle click.
- **Scroll wheel** (the strip by the camera cutout, or the left edge on phones without one): drag to scroll,
  **tap = wheel click** (middle click), **press and hold** = hold the wheel button for panning.

### Mouse & touchpad settings
Menu → Settings → **Mouse & touchpad**. Every change applies **immediately**, and the settings window doesn't block the screen,
so you can try the touchpad while you adjust:
- **Pointer speed** (0.2x–4x)
- **Acceleration** (Off / Low / Medium / High): quick swipes travel further while slow moves stay precise. Off = always the same speed.
- **Scroll speed**, and **natural scrolling** on/off (content follows your fingers, or classic mouse-wheel direction)
- **Controller stick as mouse** speed (for layouts where a stick moves the pointer)
- **Reset to defaults**

### Keyboard
- Keys are real press-and-hold keys, so holding W walks in a game. Multi-touch works (Shift+key, W+Space).
- **Shift / Ctrl / Alt / Win / Fn**: hold one while pressing a key, or tap it once to make it stick for the next key.
- **Fn** layer: number row → F1–F12, Esc → `, ⌫ → Delete, arrows → Home/End/PgUp/PgDn, i → Insert, p → PrtSc.

## Layouts

### ⌨🖱 Keyboard & Mouse: the built-in default
It is always first in the list and **never changes**: full keyboard, touchpad, Left/Right click bars,
and the controller passed straight through. It can't be edited or deleted, so you can always get back to a plain keyboard and mouse.
If you try to change it, SillyPad offers to make an editable copy.

### Your layouts
Everything else is customizable. The app comes with **Gaming** and **Browsing** to start from:

| Layout | Keyboard | Controller | On-screen buttons |
|---|---|---|---|
| **Gaming** | hidden | full **on-screen Xbox controller**: two analog sticks (tap = stick click), D-pad, A/B/X/Y, LB/RB, LT/RT, View/Guide/Menu | none |
| **Steam Deck** | hidden | normal gamepad | Steam, ⋯ Quick (Steam+A), Keyboard (Steam+X), Screenshot (Steam+R1) |
| **Browsing** | hidden | left stick = mouse, right stick = scroll, A = click, B = right click, LB/RB = switch tabs, X = back, Y = new tab | Back, Forward, New tab, Close |

Each layout stores: keyboard shown or hidden, on-screen buttons, controller mapping, and stick modes.
**Quick swap:** open the drawer and tap a layout.

## Sharing layouts (QR code or text)
In the drawer, under **SHARE LAYOUTS**:
- **Show QR code for this layout**: a friend opens SillyPad's drawer on their phone and taps **Scan a QR code to import**.
- **Send this layout as text**: sends a `SILLYPAD1:…` code through Messages, email, Discord and similar apps.
  The friend can share that message straight to SillyPad, or copy it and use **Import a pasted layout code**.
- Before importing, SillyPad shows a summary (button count, remaps, stick modes).
  Imported layouts are added to the list and never overwrite one of yours.

## Custom on-screen buttons
Open the drawer → **Add / move on-screen buttons** to enter edit mode (a small toolbar appears only while editing):
- **＋ Add button** creates a new button.
- **Drag** a button to move it. **Tap** it to change its label, action, size (S/M/L/XL), or hold vs toggle, or to delete it.
- An action can be any **key**, a **key combo** (e.g. Ctrl+Shift+Esc), a **mouse button**, or a **gamepad button**.
- Tap **Done** when you're finished. Everything saves automatically.

## Controller (GameSir etc.)
1. Put the GameSir in its **Android / HID mode** (check its manual; usually a button combo at power-on),
   then pair it with the **phone** in Android Bluetooth settings. Do not pair it with the PC.
2. The top of the drawer shows `🎮 <controller name>`, which lights up when you press buttons.
3. **Drawer → Which controller to use…** picks one controller when several are connected, or "Any".
4. **Drawer → Controller button mapping…** lets you change what every button does in the current profile.
   A button can send a different gamepad button, a key or combo, a mouse click, or nothing.
   Each stick can act as a **gamepad stick, mouse pointer, scroll wheel, WASD, arrow keys, or off**.

## Effects
In the drawer, under **EFFECTS**:
- **Tap bubbles**: each tap pops out an emoji inside a little bubble that drifts up, wobbles, and pops.
  Sets: Party, Hearts, Gaming, Cute, Nature, Food, Everything, or Off (the default).
  It's purely on the phone, so nothing is sent to the PC.
- **Bubble size**: a slider from 0.4x to 3x. Sample bubbles pop up while you drag it, so you see the size live.
- **Rumble glow border**: when the controller is told to rumble, the screen edges glow and throw sparks.
  The left edge shows the big (left) motor and the right edge shows the small (right) motor. It shimmers with the strength.
- **Vibrate controller on rumble**: passes the rumble on to the motors of the controller connected to the phone.
- **Test rumble**: plays left, then right, then both, so you can see and feel it.

> For **real in-game rumble**, run the optional **SillyPad Bridge** on the PC (see below).

## SillyPad Bridge on Windows: taskbar icon and game rules
The Bridge lives in the **taskbar** (next to the clock). Its icon colour shows the state:
**grey** = waiting for the phone, **amber** = a new phone is waiting for your OK, **green** = connected.
You also get a small notification when the phone connects.

Right-click it for:
- **Status:** which phone is connected, over Wi-Fi or Bluetooth, and the controller type.
- **Controller type:** **Auto** (default for new/unset Windows settings) uses Xbox while XInput slots are available.
  If all four fill, Auto moves one SillyPad virtual controller to PlayStation DualShock 4 to free an Xbox slot,
  or starts a new phone as PlayStation when no Xbox slot is free.
  Choose **Xbox 360** manually for XInput-only games, or **PlayStation DualShock 4** manually.
  Existing saved Xbox/PlayStation preferences are retained; select Auto once if you want mixed play.
  A migrated phone stays PlayStation for that session; Auto does not keep switching back and forth.
  A game may need its controller to rejoin after the native device change: release and press A/Cross or Start again.
  The new controller waits for a fresh phone report rather than replaying an inherited join press. Manual changes only recreate
  incompatible targets. Xbox mode falls back to PlayStation for new targets when XInput is full.
- **Game rules…:** "when *game.exe* is in front, switch the phone to my *Racing* layout"
  (optionally also change the controller type). Leaving the game switches everything back.
  The phone's layouts are offered in a list while it's connected over Wi-Fi.
- **Approved phones…:** see or remove the phones that may control this PC.
- **Rumble to phone**, **Start with Windows**, **Open log**, **Quit**.

**Keyboard and mouse always keep working,** on the desktop and in every game. Rules only change the controller type and which layout the phone shows.

**What Device Manager shows:** in Wi-Fi mode Windows never sees the phone itself, only the virtual controller the Bridge creates:
"Xbox 360 Controller for Windows" (or a Sony "Wireless Controller" when set to DualShock 4).
Keyboard and mouse input are typed directly, so they don't add devices.
The Bluetooth pairing entry for the phone can't be changed, because Windows decides it at pairing and changing it would need a kernel driver.
That's one more reason Wi-Fi mode is the recommended way.

Game rules are Windows-only for now. On the Steam Deck the bridge always presents an Xbox 360 controller.

## SillyPad Bridge (optional, Windows): in-game rumble + virtual controller
The bridge gives games a virtual controller and forwards supported rumble:

```
GameSir ─▶ Phone ─▶ PC: SillyPad gamepad ─▶ SillyPad Bridge ─▶ virtual DS4 or Xbox controller ─▶ game
                         ▲                                                           │
                         └──────────── rumble (glow + controller vibration) ─────────┘
```

1. Install the free **ViGEmBus** driver: https://github.com/nefarius/ViGEmBus/releases
2. **Double-click SillyPadBridge.exe once.** It installs itself (no admin needed), adds itself to Windows startup, and starts in the background.
   From then on it **starts silently every time you sign in**: no window, nothing to click, and only one copy ever runs.
3. Connect SillyPad. The bridge finds the phone by itself, and reconnects whenever the phone drops or comes back.
4. In games, use the virtual controller. Rumble now reaches the phone: the screen edges glow and your GameSir vibrates.

- **Updating:** double-click a newer SillyPadBridge.exe. It replaces the old one and restarts.
- **Removing:** run `SillyPadBridge.exe --uninstall`.
- **Log file:** `%LOCALAPPDATA%\SillyPad\bridge.log`. Run `--console` to watch it live.

For games that require Xbox (XInput), manually choose Xbox in the bridge settings.

**Double input?** Some games and Steam see both the phone's own gamepad and the Xbox one.
To fix that, install [HidHide](https://github.com/nefarius/HidHide/releases), hide the SillyPad gamepad, and allow `SillyPadBridge.exe` in HidHide.
Keyboard and mouse aren't affected.

Troubleshooting: `SillyPadBridge.exe --list` writes every HID device to the log. `--no-rumble` turns rumble forwarding off.

## Steam Deck (and other Linux PCs)
**Without anything installed**, SillyPad already works with a Steam Deck. Pair it in the Deck's Bluetooth settings,
then the keyboard and mouse work right away. The controller shows up in Steam as a generic gamepad;
run Steam's controller setup for it once.

**With the Steam Deck bridge** (recommended for games), Steam sees a real **Xbox 360 controller**:
- the Steam button works, including chords (Steam+A Quick Access, Steam+X keyboard, Steam+R1 screenshot)
- in-game **rumble** reaches the phone (glow + your controller vibrates)
- the phone's generic gamepad is hidden from games, so there's no double input

Install (one time, in **Desktop Mode** → Konsole):
1. If you've never set a password on the Deck, run `passwd` first (sudo needs one).
2. Download **SillyPadBridge-SteamDeck.tar.gz** from the Releases page, extract it, and in that folder run `bash install.sh`.
3. That's it. **You never need Desktop Mode for it again.** It starts automatically on every boot,
   before Gaming Mode appears, and it stays installed through SteamOS updates.
   Check it with `systemctl status sillypad-bridge`; remove it with `bash uninstall.sh`.

Built to come up reliably on its own:
- If the virtual-controller driver isn't ready yet during boot, the bridge waits for it instead of giving up,
  and the service is set to keep retrying forever.
- After the first connection the phone is marked as **trusted**, so after a reboot or sleep
  it reconnects automatically without anyone touching the Deck.
- The virtual Xbox controller stays in place while the phone is away, so games don't lose the controller.

Desktop Mode is needed only for that one-time install, because that's where you can type the admin password.

On the phone, pick the **Steam Deck** layout: on-screen **Steam**, **⋯ Quick** (Quick Access menu), **Keyboard** and **Screenshot** buttons.
You can make your own combos too: when choosing a gamepad button for any on-screen button or remap, SillyPad asks whether to press a second button with it.

The bridge is plain Python (SteamOS already has it) and needs no extra packages.
It also works on any Linux PC: `sudo python3 bridge/linux/sillypad_bridge_linux.py`.

## Latency: how input is kept fast
- **Nothing queues up.** Mouse movement and stick positions are merged so only the newest state is sent each Bluetooth slot.
  The link can't fall behind your hands.
- **Presses are never merged or dropped.** Keys, clicks and gamepad buttons go out immediately and in order,
  so even a very quick tap registers.
- **Unbuffered input:** touch and controller events reach the app the instant they happen, instead of once per screen frame.
- **Highest refresh rate** is requested, because most phones sample touch at the refresh rate.
- A **high-priority send thread** keeps input from waiting behind animations or drawing.
- **Low-latency mode** (drawer → Settings, on by default) keeps the Bluetooth link awake between inputs.
  That avoids the delay of waking the radio, at a small battery cost.
- Effects and haptics always run *after* the input is sent, and animations only run while visible.
- The bridge forwards each report the moment it arrives (no polling).
- Tips: two Bluetooth links (controller → phone → PC) work best with Wi-Fi on **5 GHz** or off,
  since 2.4 GHz Wi-Fi shares the radio band. Keep the phone within a few meters of the PC.

## Split-screen: several players on one PC
- **Every phone that connects is its own player** (1–5), with its own virtual controller on the PC.
  Each phone shows which player it is, and rumble goes to the right player's phone.
- **Several controllers on one phone** become extra players: the first works as usual (with your layout's mapping),
  each extra one is the next player (Menu → Mouse and controller → Split-screen).
- Keyboard and mouse input is shared: any phone can type and move the mouse.
- A phone that drops and reconnects gets its player number back, and its controller stays plugged in meanwhile,
  so games don't lose track of who's who.
- Windows XInput exposes at most four Xbox controllers. Auto uses PlayStation virtual controllers when needed, allowing
  a fifth mixed controller in games that support both types. In Grand Adventures, press A/Cross or Start
  on each additional controller to claim its seat. Phone slots are distinct from the physical Xbox numbering.

## Staying up to date
The app and SillyPad Bridge tell each other their versions when they connect:
- If the PC's Bridge is older, the phone says so (menu → connection card) and can hand the new version to the PC.
- If a phone's app is older, the PC's taskbar icon shows a notification.
- The Windows Bridge checks GitHub once a day for a new release (only the version number is fetched) and offers it
  in its taskbar menu (**Get update**). Turn this off with **Check for updates daily**.

## Bass rumble
Menu → Mouse and controller → **Bass rumble**: **Off / Glow only / Glow + vibrate**, with a sensitivity slider.
SillyPad Bridge listens to what your PC or Steam Deck is playing and sends the phone only **how strong the deep bass is**
(below ~120 Hz, including a 5.1/7.1 subwoofer channel), 50 times a second. No sound ever leaves the computer, and it
only listens while bass rumble is on. It uses about 1% of one CPU core. **Glow strength** sets how bright the glow is.

## Animations
Touchpad ripples and trails, key pops, controller button flashes and stick trails, a staggered menu, a shimmer when
the PC connects, and a crossfade when switching layouts. Menu → Look and feel → **Animations**: Full / Subtle / Off.
They're always drawn after your input has been sent, so they never add lag.

## Color schemes
**Drawer → Color scheme**: Midnight, Ocean, Ember, Forest, Neon, Light.

## Publishing on Google Play
Everything for the Play Store is in `store/`: the step-by-step guide (`PUBLISHING.md`), listing texts, privacy policy,
Data safety answers, the 512×512 icon and the feature graphic.

## Getting the Bridge onto a computer
In SillyPad: menu → **Set up your PC / Steam Deck**. The phone downloads the latest SillyPad Bridge from this repo's
GitHub Releases once, then shares it on your local network (Wi-Fi, hotspot or USB tethering). On the computer, type the
address SillyPad shows into the browser:
- **Windows:** download and run SillyPadBridge.exe.
- **Steam Deck:** copy the one-line command from the page into Konsole.

There's also **Send link instead**, to download from GitHub on the computer. This needs the repository to be public, with a release published.

## Build it yourself
- **Phone app:** open this folder in [Android Studio](https://developer.android.com/studio) and press **Run ▶**, or run `./gradlew assembleDebug`.
- **Bridge:** `pip install -r bridge/requirements.txt`, then `python bridge/sillypad_bridge.py`. Tests: `python bridge/test_bridge.py`.

## Troubleshooting the connection
**The PC treats the phone as a phone, not a keyboard/mouse/controller.**
The PC learns what a device is when they pair, and only while SillyPad is open does the phone advertise itself as a keyboard, mouse and controller.
If they were paired before, or while SillyPad was closed, the PC keeps treating it as a phone. Pair them again:
1. PC: Settings → Bluetooth & devices → the phone → ⋯ → **Remove device**.
2. Phone: Bluetooth settings → the PC → **Forget**.
3. With SillyPad open: menu → **Connect to PC → Find PCs nearby** → tap the PC (or pair from the PC). Accept the code on both.

Still only a phone on Windows? Control Panel → **Devices and Printers** → right-click the phone → Properties → **Services** → tick **Drivers for keyboard, mice, etc. (HID)**.
The phone icon may stay; what matters is that keyboard, mouse and game controller devices appear for it.
SillyPad shows these steps by itself when a connection fails.

**Still stuck?** Menu → Connect to PC → **Connection diagnostics** → Copy, and share the text.

**Rumble doesn't vibrate the controller.** Many Bluetooth controllers don't let Android use their motors.
Menu → Effects → **Rumble vibrates** lets you choose controller, phone, or both. The test tells you what actually vibrated.

## First-time PC pairing
1. If the phone was ever paired with the PC, **remove it on the PC first**.
2. In SillyPad, open the drawer → **Connect to PC… → "Pair a new PC"**. Then on the PC, go to **Add device → Bluetooth** and pick the phone.
3. After that, pick your PC from the same menu (it also reconnects automatically).

## PC-side gamepad notes
The PC sees a standard HID gamepad laid out like an Xbox pad (buttons 1–11 = A, B, X, Y, LB, RB, Back, Start, L3, R3, Guide).
**Steam games** map it automatically through Steam Input.
For non-Steam games that only accept Xbox (XInput) controllers, add the game to Steam, or use x360ce / DS4Windows.

## Source files
| File | What it does |
|---|---|
| `HidDescriptor.kt` | Tells the PC the phone is a keyboard + mouse + gamepad |
| `HidController.kt` | Bluetooth connection and sending input to the PC |
| `GamepadState.kt` | Reads the physical controller (`ControllerReader`) and builds gamepad reports |
| `InputRouter.kt` | The translator: applies the profile mapping, stick modes, and button actions |
| `KeyboardView.kt` | The docked landscape keyboard |
| `TouchpadView.kt` | Touchpad gestures and Left/Right click bars |
| `ButtonLayer.kt` | Custom on-screen buttons (use + drag-to-edit) |
| `Dialogs.kt` | Action picker, button editor, controller mapping, profile management |
| `Model.kt` | Layouts (incl. the locked Keyboard & Mouse default), actions, color schemes, saving |
| `EdgeHandle.kt` | The movable menu handle on the screen edge |
| `EffectsView.kt` | Tap-bubble emojis and the rumble glow/spark border |
| `Rumble.kt` | Vibrates the controller connected to the phone |
| `bridge/sillypad_bridge.py` | Windows helper: virtual Xbox controller + in-game rumble |
| `bridge/linux/sillypad_bridge_linux.py` | Steam Deck / Linux helper: virtual Xbox 360 controller + rumble |
| `NetLink.kt` | Wi-Fi mode: finds SillyPad Bridge, sends input, receives rumble |
| `bridge/sillypad_net.py` | Wi-Fi protocol shared by both bridges (discovery, approval, input) |
| `bridge/sillypad_tray.py` | Windows taskbar icon, settings, game rules, DualShock 4 option |
| `BridgeShare.kt` | Set up your PC: downloads the Bridge once and serves it to the computer's browser |
| `Share.kt` | Layout codes and QR codes for sharing |
| `MainActivity.kt` | Screen layout, the slide-out drawer, menus |
