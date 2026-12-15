"""Game casting: a game hands one player's view to that player's own device (run: python3 bridge/test_cast.py)."""
import io
import os
import socket
import struct
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_cast as cast  # noqa: E402
import sillypad_screen as screen  # noqa: E402


def wait_for(cond, t=3.0):
    end = time.time() + t
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.02)
    return False


def jpeg(w=320, h=180, colour=(200, 40, 40)):
    from PIL import Image
    b = io.BytesIO(); Image.new("RGB", (w, h), colour).save(b, "JPEG"); return b.getvalue()


def msg(kind, player, body):
    return struct.pack(">I", 2 + len(body)) + bytes([kind, player]) + body


def free_port():
    s = socket.socket(); s.bind(("127.0.0.1", 0)); p = s.getsockname()[1]; s.close(); return p


def test_jpeg_size_reads_the_header():
    assert cast.jpeg_size(jpeg(320, 180)) == (320, 180)
    assert cast.jpeg_size(b"nonsense") == (0, 0)


def test_the_game_casts_a_view_and_it_reaches_the_device_as_is():
    calls = []
    feed = cast.GameFeed(log=lambda *_: None)
    feed.on_cast = lambda p, on: calls.append((p, on))
    port = free_port(); feed.start(port)
    game = socket.create_connection(("127.0.0.1", port))
    try:
        game.sendall(msg(cast.K_CAST, 2, b"\x01"))
        assert wait_for(lambda: calls == [(2, True)])
        pic = jpeg()
        game.sendall(msg(cast.K_FRAME, 2, pic))
        assert wait_for(lambda: feed.latest(2) is not None)
        src = cast.CastSource(feed, None)
        assert src.windows() == [("game:2", "Grand Adventures: Player 2")]
        assert src.rect("game:2") == (0, 0, 320, 180)
        # the device's second screen, pre-picked for the cast view: the JPEG arrives exactly as the game sent it
        pc, phone = socket.socketpair()
        handler = screen.screen_handler(lambda: src, log=lambda *_: None)
        handler.preselect("deck1", "game:2", cast.TITLE % 2)
        import threading
        threading.Thread(target=handler, args=(pc, "deck1"), daemon=True).start()
        phone.settimeout(3)
        got = b""
        end = time.time() + 3
        frame = None
        while time.time() < end and frame is None:
            got += phone.recv(1 << 20)
            while len(got) >= 5:
                n = struct.unpack(">I", got[:4])[0]
                if len(got) < 4 + n:
                    break
                kind, body = got[4], got[5:4 + n]; got = got[4 + n:]
                if kind == screen.S_FRAME:
                    frame = body
        assert frame == pic, "the cast view reaches the device untouched"
        phone.close()
        game.close()                                            # the game quits: every view comes home
        assert wait_for(lambda: (2, False) in calls) and feed.windows() == []
    finally:
        feed.stop()


def test_frames_for_players_not_cast_are_ignored():
    feed = cast.GameFeed(log=lambda *_: None)
    port = free_port(); feed.start(port)
    game = socket.create_connection(("127.0.0.1", port))
    try:
        game.sendall(msg(cast.K_FRAME, 3, jpeg()))
        time.sleep(0.2)
        assert feed.latest(3) is None
    finally:
        game.close(); feed.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
