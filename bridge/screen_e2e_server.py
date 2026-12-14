"""Test helper: a real bridge server with a fake 256x384 'emulator' window, for the app's ScreenLinkTest.
Prints the port, then logs every touch as 'TOUCH action x y' on stdout."""
import os
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_net as n  # noqa: E402
import sillypad_screen as sc  # noqa: E402
from PIL import Image, ImageDraw  # noqa: E402


class Fake:
    def windows(self):
        return [("7", "melonDS 1.0"), ("8", "Notepad")]

    def rect(self, wid):
        return (100, 50, 356, 434) if wid == "7" else None

    def grab(self, rect):
        w, h = rect[2] - rect[0], rect[3] - rect[1]
        img = Image.new("RGB", (w, h), (0, 0, 255) if rect[1] > 50 else (255, 0, 0))   # bottom half: blue
        ImageDraw.Draw(img).rectangle([0, 0, 20, 20], fill=(255, 255, 255))
        return img

    def touch(self, action, x, y):
        print(f"TOUCH {action} {x} {y}", flush=True)


trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "t.json"))
trust.trust("phoneE2E", "Test phone")
srv = n.NetServer("E2E", trust, lambda *a: None, lambda *a: True, log=lambda *a: None, port=0, host="127.0.0.1",
                  on_screen=sc.screen_handler(Fake, log=lambda *a: None)).start()
print(f"PORT {srv.port}", flush=True)
time.sleep(float(sys.argv[1]) if len(sys.argv) > 1 else 30)
