"""
SillyPad Handheld: use a Steam Deck (or ROG Ally X) as a controller for a PC running SillyPad Bridge.

Run it on the handheld (on the Deck, add it to Steam so it runs in Game Mode). It finds the PC on the
network, asks once to be allowed, then sends the handheld's own controls to the PC as that player's Xbox
controller. Game rumble comes back to the handheld. Everyone in the family can join the same game: each
phone and handheld is its own player, and the PC's tray menu (Player order) swaps who is player 1-4.

It never controls the PC on its own: it opens to a menu of the PCs it found, and only after you pick one
and press A does it send anything. Hold View + Menu (Back + Start) to stop controlling (back to the menu);
hold them again in the menu to quit. Leaving the app (Steam button, another game) lets go of everything.
"""
import os
import sys
import time

# Steam Deck: in Game Mode Steam hands games the Deck's controls as one standard gamepad (Steam Input).
# SDL could also open the raw Deck controller itself, giving two of everything: use only Steam's.
os.environ.setdefault("SDL_JOYSTICK_HIDAPI_STEAMDECK", "0")
os.environ.setdefault("SDL_JOYSTICK_HIDAPI_STEAM", "0")
os.environ.setdefault("SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS", "0")      # stay up when Steam's overlay opens
# In Game Mode the window often isn't told it has focus at first, and SDL ignores controllers without focus by
# default: the buttons did nothing until something (a tap, the Steam button) gave it focus. Listen regardless.
os.environ.setdefault("SDL_JOYSTICK_ALLOW_BACKGROUND_EVENTS", "1")

import pygame
from pygame._sdl2 import controller as sdlc

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import handheld_core as core  # noqa: E402
import handheld_gyro as hgyro  # noqa: E402
import handheld_screen as hscreen  # noqa: E402
import handheld_update as hupdate  # noqa: E402
import io  # noqa: E402

PLAYER_COLORS = {1: (76, 175, 80), 2: (33, 150, 243), 3: (244, 67, 54), 4: (255, 193, 7), 5: (171, 71, 188)}
BG, FG, DIM = (24, 20, 40), (240, 240, 250), (150, 150, 175)

# SDL's game controller buttons -> SillyPad's button names
SDL_BUTTONS = {
    pygame.CONTROLLER_BUTTON_A: "a", pygame.CONTROLLER_BUTTON_B: "b", pygame.CONTROLLER_BUTTON_X: "x",
    pygame.CONTROLLER_BUTTON_Y: "y", pygame.CONTROLLER_BUTTON_LEFTSHOULDER: "lb",
    pygame.CONTROLLER_BUTTON_RIGHTSHOULDER: "rb", pygame.CONTROLLER_BUTTON_BACK: "back",
    pygame.CONTROLLER_BUTTON_START: "start", pygame.CONTROLLER_BUTTON_LEFTSTICK: "l3",
    pygame.CONTROLLER_BUTTON_RIGHTSTICK: "r3", pygame.CONTROLLER_BUTTON_GUIDE: "guide",
}
MOUSE_BITS = {1: 1, 3: 2, 2: 4}          # SDL: 1 left, 2 middle, 3 right -> SillyPad mouse button bits

SDL_DPAD = {
    pygame.CONTROLLER_BUTTON_DPAD_UP: "up", pygame.CONTROLLER_BUTTON_DPAD_DOWN: "down",
    pygame.CONTROLLER_BUTTON_DPAD_LEFT: "left", pygame.CONTROLLER_BUTTON_DPAD_RIGHT: "right",
}


def read_state(pad):
    """The controller right now, as handheld_core.pad_report wants it."""
    ax = lambda a: pad.get_axis(a) / 32767.0
    dead = lambda v: 0.0 if abs(v) < 0.06 else v                        # tiny stick drift stays at rest
    return dict(
        buttons={name for b, name in SDL_BUTTONS.items() if pad.get_button(b)},
        dpad={name for b, name in SDL_DPAD.items() if pad.get_button(b)},
        lx=dead(ax(pygame.CONTROLLER_AXIS_LEFTX)), ly=dead(ax(pygame.CONTROLLER_AXIS_LEFTY)),
        rx=dead(ax(pygame.CONTROLLER_AXIS_RIGHTX)), ry=dead(ax(pygame.CONTROLLER_AXIS_RIGHTY)),
        lt=max(0.0, ax(pygame.CONTROLLER_AXIS_TRIGGERLEFT)), rt=max(0.0, ax(pygame.CONTROLLER_AXIS_TRIGGERRIGHT)),
    )


class App:
    def __init__(self, fullscreen=True):
        pygame.init()
        sdlc.init()
        flags = pygame.FULLSCREEN if fullscreen else 0
        self.screen = pygame.display.set_mode((1280, 800) if not fullscreen else (0, 0), flags)
        pygame.display.set_caption("SillyPad Handheld")
        pygame.mouse.set_visible(False)
        # No pointer grab: grabbing (relative mouse mode) made a tap on the touchscreen click wherever the hidden
        # pointer was, not where the finger was, so the side buttons never got taps. Instead the pointer is put
        # back in the middle each frame while controlling, so the trackpad still moves the PC's mouse endlessly.
        self.warped = None
        self.big = pygame.font.SysFont(None, 260)
        self.mid = pygame.font.SysFont(None, 56)
        self.small = pygame.font.SysFont(None, 34)
        self.pad = None
        self.link = None
        self.bridges, self.which = [], 0
        self.status, self.connected, self.player = "Looking for your PC…", False, -1
        self.rumble_until = 0
        self.quit_held = 0.0
        self.last_search = 0.0
        self.prev_buttons, self.prev_dpad = None, set()
        self.focused = True
        self.hold_off = False                     # View + Menu still held after stopping: don't quit too
        self.mdx = self.mdy = 0.0; self.mwheel = 0; self.mbuttons = 0     # the trackpad's mouse, since last frame
        self.mouse_speed = 1.5
        # the gyro mouse: tilt the handheld to move the PC's pointer (L3 + R3 turns it on and off)
        self.gyro = None                          # handheld_gyro.SdlGyro for the pad, when it has a gyro
        self.gyro_on = False
        self.gyro_mouse = hgyro.GyroMouse()
        self.gyro_note_until = 0.0
        self.last_step = time.time()
        # the second screen: a PC window on this display, touches as clicks there
        self.scr = None                           # handheld_screen.ScreenClient while it's open
        self.scr_mode = None                      # None, "pick" (choose a window) or "view"
        self.windows, self.crop = [], "all"
        self.jpeg = None; self.frame = None; self.scr_status = ""
        self.buttons_hit = {}                     # touch buttons drawn this frame: name -> Rect
        self.finger_down = False
        self.pending_switch = None                # (from the network thread; applied on the main loop)
        self.cast_view = False                    # showing a game's cast view of this player
        self.panel_hit = {}
        self.ui_click_held = False
        self.want_quit = False                       # the side panel's buttons this frame (taps never reach the PC)
        self.no_pad_since = time.time()
        self.tried_raw = False                    # fell back to reading the Deck's own controls
        self.updater = hupdate.Updater()
        if not os.environ.get("SILLYPAD_NO_UPDATE_CHECK"):
            self.updater.check()                  # quietly, in the background

    # --- the PC ---
    # Nothing is controlled until the user picks a PC and presses A: jumping on the Deck to play a game in
    # handheld mode must never send button presses to the PC by accident.
    def search(self):
        found = sorted(core.discover(timeout=1.0), key=lambda b: b[3])
        self.last_search = time.time()
        keep = self.bridges[self.which][2] if self.bridges else None
        self.bridges = found
        self.which = next((i for i, b in enumerate(found) if b[2] == keep), 0)

    def start_controlling(self):
        if not self.bridges:
            return
        host, port, _bid, name = self.bridges[self.which]
        self.player = -1
        self.status = f"Connecting to {name}…"
        self.link = core.Link(host, port, on_status=self.on_status, on_player=self.on_player, on_rumble=self.on_rumble,
                              on_switch=self.on_switch).start()

    def stop_controlling(self):
        self.close_screen()
        if self.link:
            self.link.send_mouse(0, force=True)
            self.link.stop()                       # the PC lets go of this player's buttons
        self.link = None
        self.connected, self.player = False, -1
        self.status = "Not controlling the PC"
        self.on_rumble(0, 0)

    @property
    def controlling(self):
        return self.link is not None

    def on_status(self, text, connected):
        self.status, self.connected = text, connected

    def on_player(self, n):
        self.player = n

    def on_switch(self, layout, program):
        """The PC asked: a game sent this player's view here ("Second screen") or took it back ("")."""
        self.pending_switch = layout

    def _apply_switch(self):
        layout, self.pending_switch = self.pending_switch, None
        if layout is None:
            return
        if layout.lower() == "second screen":
            self.open_screen()
            self.scr_mode = "view"                    # straight to the picture: the PC already picked it
            self.cast_view = True
        elif layout == "" and self.cast_view:
            self.cast_view = False
            self.close_screen()

    def on_rumble(self, big, small):
        if self.pad is not None:
            try:
                ms = 0 if big == 0 and small == 0 else 1000                 # until the game says otherwise
                self.pad.rumble(small, big, ms)
            except Exception:  # noqa: BLE001 - some controllers can't rumble
                pass
        self.rumble_until = time.time() + (0.15 if big or small else 0)

    # --- the handheld's own controls ---
    def find_pad(self):
        if self.pad is None and not self.tried_raw and time.time() - self.no_pad_since > 2.5:
            # Nothing from Steam (started outside Steam, or Steam Input off for it): read the Deck's own controls
            self.tried_raw = True
            os.environ["SDL_JOYSTICK_HIDAPI_STEAMDECK"] = "1"
            os.environ["SDL_JOYSTICK_HIDAPI_STEAM"] = "1"
            try:
                sdlc.quit(); pygame.joystick.quit(); pygame.joystick.init(); sdlc.init()
            except Exception:  # noqa: BLE001
                pass
        if self.pad is None and sdlc.get_count() > 0:
            for i in range(sdlc.get_count()):
                if sdlc.is_controller(i):
                    self.pad = sdlc.Controller(i)
                    self.drop_gyro()
                    g = hgyro.SdlGyro(i)
                    self.gyro = g if g.ok else (g.close() or None)
                    break

    def drop_gyro(self):
        if self.gyro is not None:
            self.gyro.close()
        self.gyro = None

    def step(self):
        now = time.time()
        dt = min(0.1, now - self.last_step); self.last_step = now
        for e in pygame.event.get():
            if e.type == pygame.QUIT:
                return False
            if e.type in (pygame.CONTROLLERDEVICEADDED, pygame.CONTROLLERDEVICEREMOVED):
                self.pad = None; self.prev_buttons = None; self.drop_gyro(); self.no_pad_since = time.time()
            if e.type == pygame.KEYDOWN and e.key == pygame.K_ESCAPE:
                return False
            # The Deck's right trackpad (Steam's "Gamepad with Mouse Trackpad" layout) moves a mouse here:
            # while controlling, it's the PC's mouse
            if e.type in (pygame.FINGERDOWN, pygame.FINGERMOTION, pygame.FINGERUP):
                self.on_finger(e); continue
            if getattr(e, "touch", False):
                continue                                                     # the touchscreen's pretend mouse: not the trackpad
            if e.type == pygame.MOUSEBUTTONDOWN and e.button == 1 and self.click_ui(e.pos):
                self.mdx = self.mdy = 0.0                                    # (the pointer's jump to the finger)
                continue                                                     # a tap on our buttons (Steam sends touches as clicks)
            if e.type == pygame.MOUSEBUTTONUP and e.button == 1 and self.ui_click_held:
                self.ui_click_held = False; continue
            if e.type == pygame.MOUSEMOTION:
                if self.warped is not None and tuple(e.pos) == self.warped:
                    self.warped = None; continue                             # our own move back to the middle
                self.mdx += e.rel[0]; self.mdy += e.rel[1]
            elif e.type in (pygame.MOUSEBUTTONDOWN, pygame.MOUSEBUTTONUP) and e.button in MOUSE_BITS:
                bit = MOUSE_BITS[e.button]
                self.mbuttons = self.mbuttons | bit if e.type == pygame.MOUSEBUTTONDOWN else self.mbuttons & ~bit
            elif e.type == pygame.MOUSEWHEEL:
                self.mwheel += e.y
            # Steam button, the overlay, or another game in front: let go of everything until we're back
            if e.type in (pygame.WINDOWFOCUSLOST, pygame.WINDOWMINIMIZED):
                self.focused = False
                if self.link:
                    self.link.send_pad(core.pad_report({}), force=True)
            if e.type in (pygame.WINDOWFOCUSGAINED, pygame.WINDOWRESTORED):
                self.focused = True
        self.find_pad()
        if not self.controlling and time.time() - self.last_search > 3:
            self.search()
        if self.pad is not None:
            s = read_state(self.pad)
            if self.prev_buttons is None:                                  # what's held at launch (the A that
                self.prev_buttons, self.prev_dpad = s["buttons"], s["dpad"]   # started the app) isn't a press
            pressed = s["buttons"] - self.prev_buttons
            dpad_pressed = s["dpad"] - self.prev_dpad
            self.prev_buttons, self.prev_dpad = s["buttons"], s["dpad"]
            if {"back", "start"} <= s["buttons"]:                          # hold View + Menu: stop / quit
                self.quit_held = self.quit_held or time.time()
                if time.time() - self.quit_held > 1.5:
                    self.quit_held = 0.0
                    if self.controlling:
                        self.stop_controlling(); self.hold_off = True       # back to the menu (keep holding: nothing more)
                    elif not self.hold_off:
                        return False
            else:
                self.quit_held = 0.0; self.hold_off = False
            if self.controlling:
                if {"l3", "r3"} <= s["buttons"] and pressed & {"l3", "r3"}:    # both sticks clicked in: gyro mouse
                    self.toggle_gyro()
                gx = gy = 0
                g = self.gyro.read() if self.gyro_on and self.gyro is not None else None
                if g is not None:
                    gx, gy = self.gyro_mouse.step(*g, dt)
                if self.focused and not self.hold_off:
                    self.link.send_pad(core.pad_report(s))
                    self.link.send_mouse(self.mbuttons, int(self.mdx * self.mouse_speed) + gx,
                                         int(self.mdy * self.mouse_speed) + gy, self.mwheel)
                self.mdx = self.mdy = 0.0; self.mwheel = 0
                self.recentre()
            else:                                                          # the menu: pick a PC, A to start
                self.mdx = self.mdy = 0.0; self.mwheel = 0; self.mbuttons = 0   # the trackpad does nothing here
                if self.bridges:
                    if "down" in dpad_pressed: self.which = (self.which + 1) % len(self.bridges)
                    if "up" in dpad_pressed: self.which = (self.which - 1) % len(self.bridges)
                    if "a" in pressed and self.focused: self.start_controlling()
                if "y" in pressed: self.search()
        self._apply_switch()
        if self.updater.state == "ready":
            self.updater.restart()
        if self.want_quit:
            return False
        self.draw()
        return True

    def recentre(self):
        """While controlling, keep the hidden pointer in the middle so the trackpad never runs into an edge."""
        if not self.focused or self.scr_mode is not None:
            return
        w, h = self.screen.get_size()
        c = ((w - self.PANEL_W) // 2, h // 2)
        if pygame.mouse.get_pos() != c:
            self.warped = c
            try:
                pygame.mouse.set_pos(c)
            except pygame.error:
                self.warped = None

    def click_ui(self, pos):
        """A click (or a touch Steam turned into one) on a button: do it, and keep it from the PC."""
        for name, r in list(self.panel_hit.items()) + list(self.buttons_hit.items()):
            if r.collidepoint(pos):
                self.ui_click_held = True
                self.tap(name)
                return True
        if not self.controlling:                       # in the menu nothing goes to the PC anyway
            return True
        return False

    def toggle_gyro(self):
        self.gyro_on = not self.gyro_on
        self.gyro_mouse.reset()
        self.gyro_note_until = time.time() + 2.5

    # --- the second screen ---
    def open_screen(self):
        if self.scr is None and self.link is not None:
            self.scr = hscreen.ScreenClient(self.link.host, self.link.port, self.link.dev_id,
                                            on_frame=self.on_jpeg, on_status=self.on_scr_status, on_list=self.on_windows).start()
        self.scr_mode = "pick"
        if self.scr:
            self.scr.ask_list()

    def close_screen(self):
        if self.scr:
            if self.finger_down:
                self.scr.touch(hscreen.TOUCH_UP, 0.5, 0.5)
            self.scr.stop()
        self.scr = None; self.scr_mode = None; self.frame = None; self.jpeg = None; self.finger_down = False

    def on_jpeg(self, b):
        self.jpeg = b                                                        # the newest picture; drawn next frame

    def on_scr_status(self, t):
        self.scr_status = t

    def on_windows(self, rows):
        self.windows = rows

    def picture_rect(self):
        w, h = self.screen.get_size()
        if self.frame is None:
            return pygame.Rect(0, 0, w, h)
        fw, fh = self.frame.get_size()
        k = min(w / fw, h / fh)
        pw, ph = int(fw * k), int(fh * k)
        return pygame.Rect((w - pw) // 2, (h - ph) // 2, pw, ph)

    def on_finger(self, e):
        w, h = self.screen.get_size()
        x, y = e.x * w, e.y * h
        if e.type == pygame.FINGERDOWN:
            for name, r in list(self.panel_hit.items()) + list(self.buttons_hit.items()):
                if r.collidepoint(x, y):
                    self.tap(name); return
        if self.scr_mode == "view" and self.scr:
            r = self.picture_rect()
            nx, ny = (x - r.x) / max(1, r.w), (y - r.y) / max(1, r.h)
            if e.type == pygame.FINGERDOWN and 0 <= nx <= 1 and 0 <= ny <= 1:
                self.finger_down = True; self.scr.touch(hscreen.TOUCH_DOWN, nx, ny)
            elif e.type == pygame.FINGERMOTION and self.finger_down:
                self.scr.touch(hscreen.TOUCH_MOVE, nx, ny)
            elif e.type == pygame.FINGERUP and self.finger_down:
                self.finger_down = False; self.scr.touch(hscreen.TOUCH_UP, nx, ny)

    def tap(self, name):
        if name == "stop":
            self.stop_controlling()
        elif name == "connect":
            self.start_controlling()
        elif name == "search":
            self.search()
        elif name == "gyro":
            self.toggle_gyro()
        elif name == "update":
            if self.updater.state == "available":
                self.updater.update()
            elif self.updater.state not in ("checking", "downloading"):
                self.updater.check()
        elif name == "quit":
            self.want_quit = True
        elif name.startswith("pc:"):
            self.which = int(name[3:])
            self.start_controlling()
        elif name == "screen":
            self.open_screen()
        elif name == "close":
            self.close_screen()
        elif name.startswith("crop:"):
            self.crop = name[5:]
        elif name.startswith("win:") and self.scr:
            wid, title = name[4:].split("\t", 1)
            self.scr.show(wid, title, crop=self.crop)
            self.scr_mode = "view"

    def button(self, name, label, rect, on=False):
        pygame.draw.rect(self.screen, (110, 90, 190) if on else (60, 52, 100), rect, border_radius=16)
        img = self.small.render(label, True, FG)
        self.screen.blit(img, (rect.centerx - img.get_width() // 2, rect.centery - img.get_height() // 2))
        self.buttons_hit[name] = rect

    def draw_screen(self):
        sc = self.screen; w, h = sc.get_size()
        sc.fill((0, 0, 0) if self.scr_mode == "view" else BG)
        if self.scr_mode == "view":
            if self.jpeg is not None:
                b, self.jpeg = self.jpeg, None
                try:
                    self.frame = pygame.image.load(io.BytesIO(b), "frame.jpg").convert()
                except pygame.error:
                    pass
                if self.scr:
                    self.scr.ack()                                           # shown: send the next one
            if self.frame is not None:
                r = self.picture_rect()
                sc.blit(pygame.transform.scale(self.frame, (r.w, r.h)), r.topleft)      # crisp: pixel-art games stay sharp
            else:
                self.text(self.mid, self.scr_status or "Waiting for the picture…", h // 2, DIM)
            self.button("close", "X", pygame.Rect(w - 74, 10, 64, 64))
            return
        self.text(self.mid, "Show a PC window", 30)
        for i, c in enumerate(("all", "top", "bottom")):
            self.button(f"crop:{c}", {"all": "Whole window", "top": "Top half", "bottom": "Bottom half"}[c],
                        pygame.Rect(w // 2 - 330 + i * 225, 100, 210, 60), on=self.crop == c)
        if not self.windows:
            self.text(self.small, self.scr_status or "Asking the PC for its windows…", 220, DIM)
        for i, (wid, title) in enumerate(self.windows[:7]):
            self.button(f"win:{wid}\t{title}", title[:48], pygame.Rect(w // 2 - 360, 190 + i * 76, 720, 64))
        self.button("close", "Back", pygame.Rect(20, 20, 120, 60))
        self.text(self.small, "Tap a window to show it here; touching it clicks on the PC", h - 60, DIM)

    def text(self, font, t, y, col=FG):
        img = font.render(t, True, col)
        cw = getattr(self, "content_w", 0) or self.screen.get_width()
        self.screen.blit(img, (cw // 2 - img.get_width() // 2, y))

    PANEL_W = 230

    def panel(self):
        """The side menu: big buttons to tap, always there (except over a PC window, which has its own X)."""
        sc = self.screen; w, h = sc.get_size()
        self.panel_hit = {}
        x = w - self.PANEL_W
        pygame.draw.rect(sc, (34, 29, 56), (x, 0, self.PANEL_W, h))
        items = []
        if self.controlling:
            items += [("stop", "Stop controlling", (190, 70, 70)), ("screen", "PC screen", None),
                      ("gyro", "Gyro mouse: " + ("ON" if self.gyro_on else "off"), (60, 140, 80) if self.gyro_on else None)]
        else:
            if self.bridges:
                items.append(("connect", "Connect", (60, 140, 80)))
            items.append(("search", "Search again", None))
        up = self.updater.state
        items.append(("update", {"available": "Update now!", "downloading": "Updating…", "checking": "Checking…",
                                  "ready": "Restarting…"}.get(up, "Check for update"),
                      (200, 140, 30) if up == "available" else None))
        items.append(("quit", "Quit", None))
        bh = min(96, (h - 40) // max(1, len(items)) - 14)
        for i, (name, label, col) in enumerate(items):
            r = pygame.Rect(x + 14, 20 + i * (bh + 14), self.PANEL_W - 28, bh)
            pygame.draw.rect(sc, col or (70, 60, 120), r, border_radius=18)
            img = self.small.render(label, True, FG)
            sc.blit(img, (r.centerx - img.get_width() // 2, r.centery - img.get_height() // 2))
            self.panel_hit[name] = r
        if self.updater.note and up in ("available", "failed", "source", "current", "downloading", "ready"):
            note = self.small.render(self.updater.note[:60], True, (230, 190, 90) if up != "current" else DIM)
            sc.blit(note, (max(10, x - note.get_width() - 16), h - 34))

    def draw(self):
        sc = self.screen
        self.buttons_hit = {}
        if self.scr_mode is not None:
            self.panel_hit = {}
            self.content_w = 0
            self.draw_screen(); pygame.display.flip(); return
        sc.fill(BG)
        w, h = sc.get_size()
        w -= self.PANEL_W                                                  # (the right-hand side is the panel)
        self.content_w = w
        self.text(self.mid, "SillyPad Handheld", 40)
        if self.controlling:
            if self.connected and self.player > 0:
                col = PLAYER_COLORS.get(self.player, FG)
                r = 170 + (12 if time.time() < self.rumble_until else 0)
                pygame.draw.circle(sc, col, (w // 2, h // 2), r)
                num = self.big.render(str(self.player), True, BG)
                sc.blit(num, (w // 2 - num.get_width() // 2, h // 2 - num.get_height() // 2))
                self.text(self.mid, f"Player {self.player} · controlling the PC", h // 2 + 190)
            elif self.connected:
                self.text(self.mid, "5 players already: no controller slot", h // 2)
            if time.time() < self.gyro_note_until or self.gyro_on:
                if self.gyro is None and self.gyro_on:
                    note = "No gyro here: in Steam, set the gyro to \"As Mouse\" instead"
                else:
                    note = "Gyro mouse ON: tilt to move the PC's pointer" if self.gyro_on else "Gyro mouse off"
                self.text(self.small, note, 100, (120, 220, 140) if self.gyro_on else DIM)
            self.text(self.small, self.status, h - 120, DIM)
            self.text(self.small, "Tap Stop controlling on the right (or hold View + Menu) · L3 + R3: gyro mouse", h - 70, DIM)
            if not self.connected:
                self.text(self.small, "Connecting… (if the PC asks, allow the handheld there)", h // 2 + 40, DIM)
        else:
            self.text(self.mid, "Not controlling the PC", 130, DIM)
            if not self.bridges:
                self.text(self.mid, "Looking for your PC…", h // 2 - 30)
                self.text(self.small, "Is SillyPad Bridge running on it, on the same Wi-Fi?", h // 2 + 30, DIM)
            for i, (_h, _p, _b, name) in enumerate(self.bridges[:6]):
                y = 230 + i * 76
                r = pygame.Rect(w // 2 - 330, y - 14, 660, 66)
                pygame.draw.rect(sc, (70, 60, 120) if i == self.which else (44, 38, 72), r, border_radius=14)
                self.buttons_hit[f"pc:{i}"] = r                            # tap a PC to connect to it
                self.text(self.mid, name, y, FG if i == self.which else DIM)
            if self.bridges:
                self.text(self.mid, "Press A (or tap it) to control this PC", h - 190, (120, 220, 140))
            if not self.pad:
                self.text(self.small, "No controls found yet (start this from Steam in Game Mode): tap the screen meanwhile", h - 125, DIM)
            self.text(self.small, "D-pad: choose · Y: search again · or tap the buttons on the right", h - 70, DIM)
        self.panel()
        pygame.display.flip()

    def run(self):
        clock = pygame.time.Clock()
        try:
            while self.step():
                clock.tick(120)                                            # controls checked 120 times a second
        finally:
            if self.link:
                self.link.stop()
            pygame.quit()


def _log_path():
    base = os.path.join(os.path.expanduser("~"), "SillyPadHandheld")
    try:
        os.makedirs(base, exist_ok=True)
    except OSError:
        base = os.path.expanduser("~")
    return os.path.join(base, "handheld.log")


def _report_crash():
    """It didn't start (or it fell over): keep the reason in ~/SillyPadHandheld/handheld.log, and say so on screen
    where there's a desktop to say it on, so a failure is never just "nothing happens"."""
    import traceback
    path = _log_path()
    with open(path, "a", encoding="utf-8") as f:
        f.write(time.strftime("\n--- %Y-%m-%d %H:%M:%S ---\n"))
        traceback.print_exc(file=f)
    traceback.print_exc()
    msg = f"SillyPad Handheld stopped with an error.\n\nThe details are in {path}"
    for cmd in (["kdialog", "--error", msg, "--title", "SillyPad Handheld"],
                ["zenity", "--error", "--text", msg, "--title", "SillyPad Handheld"]):
        try:
            import subprocess
            subprocess.run(cmd, timeout=120)
            break
        except (OSError, Exception):  # noqa: BLE001 - no dialog tool here: the log has it
            continue


if __name__ == "__main__":
    try:
        App(fullscreen="--window" not in sys.argv).run()
    except SystemExit:
        raise
    except BaseException:  # noqa: BLE001
        _report_crash()
        sys.exit(1)
