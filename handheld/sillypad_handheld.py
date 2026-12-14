"""
SillyPad Handheld: use a Steam Deck (or ROG Ally X) as a controller for a PC running SillyPad Bridge.

Run it on the handheld (on the Deck, add it to Steam so it runs in Game Mode). It finds the PC on the
network, asks once to be allowed, then sends the handheld's own controls to the PC as that player's Xbox
controller. Game rumble comes back to the handheld. Everyone in the family can join the same game: each
phone and handheld is its own player, and the PC's tray menu (Player order) swaps who is player 1-4.

  Hold  View + Menu  (Back + Start) for 2 seconds: quit
  Press Y + View  to switch to another PC (when there's more than one)
"""
import os
import sys
import time

# Steam Deck: in Game Mode Steam hands games the Deck's controls as one standard gamepad (Steam Input).
# SDL could also open the raw Deck controller itself, giving two of everything: use only Steam's.
os.environ.setdefault("SDL_JOYSTICK_HIDAPI_STEAMDECK", "0")
os.environ.setdefault("SDL_JOYSTICK_HIDAPI_STEAM", "0")
os.environ.setdefault("SDL_VIDEO_MINIMIZE_ON_FOCUS_LOSS", "0")      # stay up when Steam's overlay opens

import pygame
from pygame._sdl2 import controller as sdlc

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import handheld_core as core  # noqa: E402

PLAYER_COLORS = {1: (76, 175, 80), 2: (33, 150, 243), 3: (244, 67, 54), 4: (255, 193, 7)}
BG, FG, DIM = (24, 20, 40), (240, 240, 250), (150, 150, 175)

# SDL's game controller buttons -> SillyPad's button names
SDL_BUTTONS = {
    pygame.CONTROLLER_BUTTON_A: "a", pygame.CONTROLLER_BUTTON_B: "b", pygame.CONTROLLER_BUTTON_X: "x",
    pygame.CONTROLLER_BUTTON_Y: "y", pygame.CONTROLLER_BUTTON_LEFTSHOULDER: "lb",
    pygame.CONTROLLER_BUTTON_RIGHTSHOULDER: "rb", pygame.CONTROLLER_BUTTON_BACK: "back",
    pygame.CONTROLLER_BUTTON_START: "start", pygame.CONTROLLER_BUTTON_LEFTSTICK: "l3",
    pygame.CONTROLLER_BUTTON_RIGHTSTICK: "r3", pygame.CONTROLLER_BUTTON_GUIDE: "guide",
}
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

    # --- the PC ---
    def search(self):
        self.bridges = sorted(core.discover(timeout=1.0), key=lambda b: b[3])
        self.last_search = time.time()
        if self.bridges and self.link is None:
            self.connect(0)

    def connect(self, i):
        if self.link:
            self.link.stop()
        self.which = i % len(self.bridges)
        host, port, _bid, name = self.bridges[self.which]
        self.player = -1
        self.link = core.Link(host, port, on_status=self.on_status, on_player=self.on_player, on_rumble=self.on_rumble).start()

    def on_status(self, text, connected):
        self.status, self.connected = text, connected

    def on_player(self, n):
        self.player = n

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
        if self.pad is None and sdlc.get_count() > 0:
            for i in range(sdlc.get_count()):
                if sdlc.is_controller(i):
                    self.pad = sdlc.Controller(i)
                    break

    def step(self):
        for e in pygame.event.get():
            if e.type == pygame.QUIT:
                return False
            if e.type in (pygame.CONTROLLERDEVICEADDED, pygame.CONTROLLERDEVICEREMOVED):
                self.pad = None
            if e.type == pygame.KEYDOWN and e.key == pygame.K_ESCAPE:
                return False
        self.find_pad()
        if self.link is None and time.time() - self.last_search > 3:
            self.search()
        if self.pad is not None:
            s = read_state(self.pad)
            if {"back", "start"} <= s["buttons"]:                          # hold View + Menu to quit
                self.quit_held = self.quit_held or time.time()
                if time.time() - self.quit_held > 2:
                    return False
            else:
                self.quit_held = 0.0
            if {"y", "back"} <= s["buttons"] and len(self.bridges) > 1:     # next PC
                self.connect(self.which + 1); time.sleep(0.4)
            if self.link is not None:
                self.link.send_pad(core.pad_report(s))
        self.draw()
        return True

    def draw(self):
        sc = self.screen
        sc.fill(BG)
        w, h = sc.get_size()
        title = self.mid.render("SillyPad Handheld", True, FG)
        sc.blit(title, (w // 2 - title.get_width() // 2, 40))
        if self.connected and self.player > 0:
            col = PLAYER_COLORS.get(self.player, FG)
            r = 170 + (12 if time.time() < self.rumble_until else 0)
            pygame.draw.circle(sc, col, (w // 2, h // 2), r)
            num = self.big.render(str(self.player), True, BG)
            sc.blit(num, (w // 2 - num.get_width() // 2, h // 2 - num.get_height() // 2))
            lab = self.mid.render(f"Player {self.player}", True, FG)
            sc.blit(lab, (w // 2 - lab.get_width() // 2, h // 2 + 190))
        elif self.connected:
            msg = self.mid.render("4 players already: no controller slot", True, FG)
            sc.blit(msg, (w // 2 - msg.get_width() // 2, h // 2))
        status = self.small.render(self.status, True, DIM)
        sc.blit(status, (w // 2 - status.get_width() // 2, h - 120))
        if not self.pad:
            hint = self.small.render("No controls found (on the Deck, start this from Steam)", True, DIM)
            sc.blit(hint, (w // 2 - hint.get_width() // 2, h - 160))
        tip = "Hold View + Menu to quit" + ("   ·   Y + View: next PC" if len(self.bridges) > 1 else "")
        t = self.small.render(tip, True, DIM)
        sc.blit(t, (w // 2 - t.get_width() // 2, h - 70))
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


if __name__ == "__main__":
    App(fullscreen="--window" not in sys.argv).run()
