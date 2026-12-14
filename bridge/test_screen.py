"""Tests for the second screen (run: python3 bridge/test_screen.py). Uses a fake window and real sockets."""
import io
import os
import socket
import struct
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(__file__))
import sillypad_net as n  # noqa: E402
import sillypad_screen as sc  # noqa: E402
from PIL import Image  # noqa: E402


class FakeSource:
    """A 'DS emulator' window 256x384 at (100, 50) whose picture changes when told to."""

    def __init__(self):
        self.open = True
        self.color = (200, 30, 30)
        self.touches = []
        self.grabs = []

    def windows(self):
        return [("7", "melonDS 1.0"), ("mon:1", "Whole screen 1 (1920x1080)")] if self.open else []

    def rect(self, wid):
        return (100, 50, 356, 434) if (self.open and wid == "7") else None

    def grab(self, rect):
        self.grabs.append(rect)
        return Image.new("RGB", (rect[2] - rect[0], rect[3] - rect[1]), self.color)

    def touch(self, action, x, y):
        self.touches.append((action, x, y))


class Phone:
    """The phone end of a screen connection."""

    def __init__(self, sock):
        self.sock = sock
        self.buf = bytearray()
        sock.settimeout(3)

    def send(self, kind, body=b""):
        self.sock.sendall(sc.phone_frame(kind, body))

    def recv(self, want=None, timeout=3.0):
        end = time.time() + timeout
        while time.time() < end:
            while len(self.buf) >= 4:
                ln = struct.unpack(">I", self.buf[:4])[0]
                if len(self.buf) < 4 + ln:
                    break
                kind, body = self.buf[4], bytes(self.buf[5:4 + ln])
                del self.buf[:4 + ln]
                if want is None or kind == want:
                    return kind, body
            try:
                self.buf += self.sock.recv(65536)
            except socket.timeout:
                break
        raise AssertionError(f"nothing of kind {want} arrived")


def session(source, memory=None):
    a, b = socket.socketpair()
    s = sc.ScreenSession(a, source, "phone1", memory if memory is not None else {}, log=lambda *_: None)
    threading.Thread(target=s.run, daemon=True).start()
    return s, Phone(b)


def test_crop_and_touch_mapping():
    r = (100, 50, 356, 434)
    assert sc.crop_rect(r, "all") == r
    assert sc.crop_rect(r, "bottom") == (100, 242, 356, 434)
    assert sc.crop_rect(r, "top") == (100, 50, 356, 242)
    assert sc.crop_rect(r, "right") == (228, 50, 356, 434)
    assert sc.touch_point((100, 242, 356, 434), 0, 0) == (100, 242)
    assert sc.touch_point((100, 242, 356, 434), 65535, 65535) == (355, 433)
    assert sc.touch_point((100, 242, 356, 434), 32768, 32768) == (228, 338)
    assert sc.fit((256, 192), 1280) == (256, 192)          # never enlarged
    assert sc.fit((2560, 1440), 1280) == (1280, 720)


def test_phone_reader_reassembles_split_messages():
    r = sc.PhoneReader()
    data = sc.phone_frame(sc.P_TOUCH, struct.pack(">BHH", 0, 1, 2)) + sc.phone_frame(sc.P_ACK)
    out = []
    for i in range(len(data)):
        out += r.feed(data[i:i + 1])
    assert out == [(sc.P_TOUCH, struct.pack(">BHH", 0, 1, 2)), (sc.P_ACK, b"")]


def test_list_select_frames_touch():
    src = FakeSource()
    s, ph = session(src)
    kind, body = ph.recv(sc.S_STATUS)
    assert b"Pick a window" in body
    ph.send(sc.P_LIST)
    _, body = ph.recv(sc.S_LIST)
    assert body.decode().split("\n")[0] == "7\tmelonDS 1.0"
    ph.send(sc.P_SELECT, "7\tbottom\tbalanced\tmelonDS 1.0".encode())
    _, jpg = ph.recv(sc.S_FRAME)
    img = Image.open(io.BytesIO(jpg))
    assert img.size == (256, 192)                           # just the bottom screen
    r, g, b = img.getpixel((128, 96))
    assert r > 150 and g < 80
    assert src.grabs[-1] == (100, 242, 356, 434)
    # a tap in the middle of the phone's picture clicks the middle of the bottom screen
    ph.send(sc.P_TOUCH, struct.pack(">BHH", sc.TOUCH_DOWN, 32768, 32768))
    ph.send(sc.P_TOUCH, struct.pack(">BHH", sc.TOUCH_UP, 32768, 32768))
    time.sleep(0.3)
    assert src.touches == [(sc.TOUCH_DOWN, 228, 338), (sc.TOUCH_UP, 228, 338)]
    s.alive = False


def test_flow_control_and_unchanged_frames():
    src = FakeSource()
    s, ph = session(src)
    ph.send(sc.P_SELECT, "7\tall\tfast\tmelonDS 1.0".encode())
    time.sleep(0.6)                                          # no acks: at most MAX_IN_FLIGHT frames go out
    assert s.frames_sent <= sc.MAX_IN_FLIGHT
    # acking lets more through, but an unchanged picture isn't re-sent more than about once a second
    for _ in range(10):
        ph.send(sc.P_ACK); time.sleep(0.05)
    assert s.frames_sent <= sc.MAX_IN_FLIGHT + 2, s.frames_sent
    before = s.frames_sent
    src.color = (10, 200, 10)                                # the picture changes: it's sent right away
    ph.send(sc.P_ACK); ph.send(sc.P_ACK)
    time.sleep(0.3)
    assert s.frames_sent > before
    s.alive = False


def test_window_closed_and_reopened():
    src = FakeSource()
    memory = {}
    s, ph = session(src, memory)
    ph.send(sc.P_SELECT, "7\tall\tbalanced\tmelonDS 1.0".encode())
    ph.recv(sc.S_FRAME)
    src.open = False
    _, body = ph.recv(sc.S_STATUS)
    while b"Waiting" not in body:
        _, body = ph.recv(sc.S_STATUS)
    assert b"melonDS" in body
    s.alive = False
    # next time this phone connects, its choice is remembered and the picture starts by itself
    src.open = True
    s2, ph2 = session(src, memory)
    ph2.recv(sc.S_FRAME)
    s2.alive = False


def test_server_screen_handshake():
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    trust.trust("phoneA", "Phone A")
    served = []
    srv = n.NetServer("TestPC", trust, lambda *a: None, lambda *a: True, log=lambda *_: None, port=0, host="127.0.0.1",
                      on_screen=lambda sock, pid: served.append(pid)).start()
    try:
        def ask(line):
            c = socket.create_connection(("127.0.0.1", srv.port), timeout=3)
            c.sendall(line)
            reply = c.recv(200)
            c.close()
            return reply
        assert ask(b"SCREEN 1 phoneA\n") == b"OK\n"
        time.sleep(0.1)
        assert served == ["phoneA"]
        assert ask(b"SCREEN 1 stranger\n").startswith(b"DENIED")   # only phones already allowed
        srv.on_screen = None
        assert ask(b"SCREEN 1 phoneA\n").startswith(b"NONE")       # e.g. the Steam Deck bridge
    finally:
        srv.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
