"""Windows-only checks of the real second-screen source (CI runs this on a Windows machine)."""
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
import sillypad_screen as sc  # noqa: E402


def test_windows_source():
    if sys.platform != "win32":
        print("skipped (not Windows)")
        return
    sc.make_dpi_aware()
    src = sc.WinSource()
    items = src.windows()
    assert any(wid == "mon:1" for wid, _ in items), items
    r = src.rect("mon:1")
    assert r and r[2] - r[0] > 100 and r[3] - r[1] > 100, r
    img = src.grab((r[0], r[1], r[0] + 200, r[1] + 150))
    assert img.size == (200, 150)
    for wid, title in items:                       # every listed window has a usable rect
        if not wid.startswith("mon:"):
            rr = src.rect(wid)
            assert rr is None or (rr[2] > rr[0] and rr[3] > rr[1]), (title, rr)
    src.touch(sc.TOUCH_MOVE, r[0] + 50, r[1] + 50)  # just a mouse move: harmless on CI
    print("windows listed:", len(items))


if __name__ == "__main__":
    test_windows_source()
    print("ok test_windows_source")
