"""The presenter's laser pointer: a glowing red dot drawn over everything on the PC's screen, moved by the
phone's gyro (SillyPad's presenter bar). A borderless, always-on-top, see-through window that clicks go
straight through. Runs on its own thread; any trouble just means no dot, never a crash."""
import queue
import sys
import threading

SIZE = 46                       # the dot's window, pixels
KEY = "#010203"                 # the see-through colour


def place(x, y, screen_w, screen_h, size=SIZE):
    """Where the dot's window goes for a laser at (x, y) (0..1 of the screen): its top-left corner."""
    x = min(1.0, max(0.0, x)); y = min(1.0, max(0.0, y))
    return int(round(x * (screen_w - 1))) - size // 2, int(round(y * (screen_h - 1))) - size // 2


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
                    elif shown[0]:
                        root.withdraw(); shown[0] = False
                root.after(8, poll)

            poll()
            root.mainloop()
        except Exception as e:  # noqa: BLE001 - no dot is fine; a crash isn't
            self.failed = True
            self.log(f"Laser pointer unavailable ({e!r}).")
