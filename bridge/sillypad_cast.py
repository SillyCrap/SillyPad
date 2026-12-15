"""SillyPad game casting: a game on this PC hands one player's view to that player's own phone or Steam Deck.

The game (e.g. The Grand Adventures of Stiffles & Larry) connects to 127.0.0.1:47802 (this PC only) and sends
    [4-byte big-endian length][kind][player][body]
        kind 1  cast on / off    body: 1 byte (1 = on, 0 = off)
        kind 2  a frame          body: a JPEG of that player's view
While a player is cast, their view is offered to the second screen as the window "game:<player>", it's
pre-picked for the device that is that player, and that device is told to switch to its second screen. Casting
off sends it back to the layout it had. The game drops the view from its split screen meanwhile, so the big
display gets the room.
"""
import socket
import struct
import threading
import time

PORT = 47802
K_CAST, K_FRAME = 1, 2
TITLE = "Grand Adventures: Player %d"


class GameFeed:
    """The frames the game sends, per player, and who is cast right now."""

    def __init__(self, log=print):
        self.log = log
        self.frames = {}            # player -> (jpeg bytes, (w, h), time)
        self.cast = set()
        self.lock = threading.Lock()
        self.on_cast = None         # (player, on) -> None: tell the device
        self.sock = None
        self.alive = False

    # --- what the second screen asks ---
    def windows(self):
        with self.lock:
            return [(f"game:{p}", TITLE % p) for p in sorted(self.cast)]

    def latest(self, player):
        with self.lock:
            return self.frames.get(player)

    # --- the game's connection ---
    def start(self, port=PORT):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("127.0.0.1", port))                 # this PC only: never the network
        self.sock.listen(2)
        self.alive = True
        threading.Thread(target=self._accept, daemon=True).start()
        return self

    def stop(self):
        self.alive = False
        try:
            self.sock.close()
        except OSError:
            pass

    def _accept(self):
        while self.alive:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn):
        mine = set()                                        # players this game connection cast
        buf = b""
        try:
            while self.alive:
                data = conn.recv(65536)
                if not data:
                    break
                buf += data
                while len(buf) >= 6:
                    n = struct.unpack(">I", buf[:4])[0]
                    if n < 2 or n > 8_000_000:
                        raise ValueError("bad length")
                    if len(buf) < 4 + n:
                        break
                    kind, player, body = buf[4], buf[5], buf[6:4 + n]
                    buf = buf[4 + n:]
                    if kind == K_CAST and body:
                        on = body[0] == 1
                        (mine.add if on else mine.discard)(player)
                        self.set_cast(player, on)
                    elif kind == K_FRAME and player in mine:
                        size = jpeg_size(body)
                        with self.lock:
                            self.frames[player] = (bytes(body), size, time.monotonic())
        except (OSError, ValueError):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass
            for p in list(mine):                            # the game closed: every view comes home
                self.set_cast(p, False)

    def set_cast(self, player, on):
        with self.lock:
            was = player in self.cast
            (self.cast.add if on else self.cast.discard)(player)
            if not on:
                self.frames.pop(player, None)
        if was != on:
            self.log(f"Game: player {player}'s view " + ("sent to their device." if on else "back on the big screen."))
            if self.on_cast:
                self.on_cast(player, on)


def jpeg_size(b):
    """(width, height) from a JPEG's header, without decoding it; (0, 0) if it can't tell."""
    i = 2
    while i + 9 < len(b):
        if b[i] != 0xFF:
            i += 1
            continue
        marker = b[i + 1]
        if marker in (0xC0, 0xC1, 0xC2):
            h, w = struct.unpack(">HH", b[i + 5:i + 9])
            return (w, h)
        seg = struct.unpack(">H", b[i + 2:i + 4])[0]
        i += 2 + seg
    return (0, 0)


class CastSource:
    """The second screen's source with the game's cast views added in front of the PC's own windows
    ([base] may be None where there are no windows to show, e.g. on Linux)."""

    def __init__(self, feed, base=None):
        self.feed, self.base = feed, base

    def windows(self):
        own = self.base.windows() if self.base is not None else []
        return self.feed.windows() + own

    def rect(self, wid):
        if str(wid).startswith("game:"):
            f = self.feed.latest(int(str(wid)[5:]))
            if f is None or f[1][0] == 0:
                return None
            return (0, 0, f[1][0], f[1][1])
        return self.base.rect(wid) if self.base is not None else None

    def jpeg(self, wid):
        """A cast view's newest picture, already a JPEG (sent on as it is): (bytes, time) or None."""
        if not str(wid).startswith("game:"):
            return None
        f = self.feed.latest(int(str(wid)[5:]))
        return (f[0], f[2]) if f else None

    def grab(self, rect):
        return self.base.grab(rect)

    def touch(self, action, x, y):
        if self.base is not None:
            self.base.touch(action, x, y)
