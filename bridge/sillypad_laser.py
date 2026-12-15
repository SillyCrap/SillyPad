"""The presenter's laser pointer: a glowing red dot drawn over everything on the PC's screen, moved by the
phone's gyro (SillyPad's presenter bar). A borderless, always-on-top, see-through window that clicks go
straight through. Runs on its own thread; any trouble just means no dot, never a crash."""
import atexit
import queue
import sys
import threading

SIZE = 46                       # the dot's window, pixels
KEY = "#010203"                 # the see-through colour


def place(x, y, screen_w, screen_h, size=SIZE):
    """Where the dot's window goes for a laser at (x, y) (0..1 of the screen): its top-left corner."""
    x = min(1.0, max(0.0, x)); y = min(1.0, max(0.0, y))
    return int(round(x * (screen_w - 1))) - size // 2, int(round(y * (screen_h - 1))) - size // 2


OCR_IDS = (32512, 32513, 32514, 32515, 32516, 32640, 32641, 32642, 32643, 32644, 32645, 32646, 32648, 32649, 32650, 32651)


def hide_pointer():
    """While the laser's on, the mouse still follows it (so a click lands where the dot is) but the arrow
    itself is hidden: every system cursor becomes a blank one. restore_pointer() puts them back."""
    if sys.platform != "win32":
        return False
    import ctypes
    u = ctypes.windll.user32
    and_mask = (ctypes.c_ubyte * 128)(*([0xFF] * 128))          # 32x32: all see-through
    xor_mask = (ctypes.c_ubyte * 128)(*([0x00] * 128))
    blank = u.CreateCursor(None, 0, 0, 32, 32, and_mask, xor_mask)
    if not blank:
        return False
    for ocr in OCR_IDS:
        u.SetSystemCursor(u.CopyIcon(blank), ocr)
    u.DestroyCursor(blank)
    return True


def restore_pointer():
    if sys.platform == "win32":
        import ctypes
        ctypes.windll.user32.SystemParametersInfoW(0x57, 0, None, 0)   # SPI_SETCURSORS: the user's own cursors back


atexit.register(restore_pointer)            # never leave the pointer invisible if the bridge closes mid-point


class LaserOverlay:
    def __init__(self, log=print):
        self.log = log
        self.q = queue.Queue()
        self.thread = None
        self.failed = False

    def update(self, x, y, on):
        if self.failed:
            return
        if self.thread is None:
            if not on:
                return
            self.thread = threading.Thread(target=self._run, daemon=True)
            self.thread.start()
        self.q.put((x, y, on))

    def _run(self):
        try:
            import tkinter as tk
            root = tk.Tk()
            root.overrideredirect(True)
            root.attributes("-topmost", True)
            root.configure(bg=KEY)
            if sys.platform == "win32":
                root.attributes("-transparentcolor", KEY)
            c = tk.Canvas(root, width=SIZE, height=SIZE, bg=KEY, highlightthickness=0)
            c.pack()
            for r, col in ((22, "#5a0a0a"), (17, "#a01010"), (12, "#e01818"), (8, "#ff3030"), (4, "#ffd0d0")):
                c.create_oval(SIZE // 2 - r, SIZE // 2 - r, SIZE // 2 + r, SIZE // 2 + r, fill=col, outline="")
            root.update_idletasks()
            if sys.platform == "win32":                       # clicks go through it; not in the taskbar
                import ctypes
                hwnd = ctypes.windll.user32.GetParent(root.winfo_id())
                style = ctypes.windll.user32.GetWindowLongW(hwnd, -20)
                ctypes.windll.user32.SetWindowLongW(hwnd, -20, style | 0x80000 | 0x20 | 0x80 | 0x8)
            root.withdraw()
            sw, sh = root.winfo_screenwidth(), root.winfo_screenheight()
            shown = [False]

            def poll():
                last = None
                try:
                    while True:
                        last = self.q.get_nowait()
                except queue.Empty:
                    pass
                if last is not None:
                    x, y, on = last
                    if on:
                        left, top = place(x, y, sw, sh)
                        root.geometry(f"{SIZE}x{SIZE}+{left}+{top}")
                        if not shown[0]:
                            root.deiconify(); root.attributes("-topmost", True); shown[0] = True
                            try:
                                hide_pointer()                      # just the dot, not the dot and an arrow
                            except Exception:  # noqa: BLE001
                                pass
                    elif shown[0]:
                        root.withdraw(); shown[0] = False
                        restore_pointer()
                root.after(8, poll)

            poll()
            root.mainloop()
        except Exception as e:  # noqa: BLE001 - no dot is fine; a crash isn't
            self.failed = True
            self.log(f"Laser pointer unavailable ({e!r}).")
