"""SillyPad Handheld: the gyro as the PC's mouse.

Tilt the handheld to move the PC's pointer. Click both sticks in (L3 + R3) to turn it on or off.

SDL reads the gyro where the device reports one (the ROG Ally, or the Deck when SDL reads its controls
directly). pygame doesn't expose SDL's sensor calls, so they're reached through ctypes in the very SDL
library pygame loaded: opening the same controller twice there gives back the same handle.
With no gyro (Steam's virtual controller has none), this quietly does nothing; Steam's own
"Gyro to Mouse" arrives as ordinary mouse motion instead, which the app already forwards.
"""
import ctypes
import glob
import math
import os

SDL_SENSOR_GYRO = 2
PIXELS_PER_RADIAN = 900.0       # a quarter turn of the wrist (~0.4 rad) crosses most of a 1080p screen
DEAD = 0.02                     # rad/s: a still hand on a table still shakes this much


class GyroMouse:
    """Turns gyro rates (rad/s, SDL's axes: +x right, +y up, +z toward you; counter-clockwise is +)
    into whole mouse steps. Pure maths, so it's tested without a gyro."""

    def __init__(self, speed=1.0):
        self.speed = speed
        self.fx = self.fy = 0.0                   # the leftover fractions of a pixel, kept for the next step

    def step(self, gx, gy, gz, dt):
        def dead(v):
            return 0.0 if abs(v) < DEAD else v - math.copysign(DEAD, v)
        k = PIXELS_PER_RADIAN * self.speed * dt
        # turning left (yaw, +y) moves the pointer left; tipping the top back toward you (pitch, +x) aims up.
        # Rolling (z) is the same turn for a handheld held at an angle, so it counts toward left/right too.
        yaw = dead(gy) + 0.5 * dead(gz)
        self.fx += -yaw * k
        self.fy += -dead(gx) * k
        dx, dy = int(self.fx), int(self.fy)
        self.fx -= dx; self.fy -= dy
        return dx, dy

    def reset(self):
        self.fx = self.fy = 0.0


def find_sdl():
    """The SDL2 library pygame itself loaded (its wheel bundles one), else whatever is already in the process."""
    try:
        import pygame
        d = os.path.dirname(pygame.__file__)
        for pat in (os.path.join(d, "SDL2*.dll"), os.path.join(d, "*SDL2*.so*"), os.path.join(d, "*SDL2*.dylib"),
                    os.path.join(os.path.dirname(d), "pygame.libs", "*SDL2-*"), os.path.join(d, ".dylibs", "*SDL2*")):
            for path in glob.glob(pat):
                try:
                    return ctypes.CDLL(path)
                except OSError:
                    pass
    except ImportError:
        pass
    import sys
    base = getattr(sys, "_MEIPASS", None)          # the single-file Windows build unpacks here
    for path in (glob.glob(os.path.join(base, "**", "SDL2*.dll"), recursive=True) if base else []) + ["SDL2"]:
        try:
            return ctypes.CDLL(path)               # by name, Windows hands back the copy pygame already loaded
        except OSError:
            pass
    try:
        lib = ctypes.CDLL(None)
        lib.SDL_GameControllerOpen                # noqa: B018 - only checks it's there
        return lib
    except (OSError, AttributeError):
        return None


class SdlGyro:
    """Reads the gyro of game controller `index`. .ok is False (and read() gives None) without one."""

    def __init__(self, index, sdl=None):
        self.ok = False
        self.gc = None
        self.sdl = sdl if sdl is not None else find_sdl()
        if self.sdl is None:
            return
        try:
            s = self.sdl
            s.SDL_GameControllerOpen.restype = ctypes.c_void_p
            s.SDL_GameControllerOpen.argtypes = [ctypes.c_int]
            s.SDL_GameControllerHasSensor.argtypes = [ctypes.c_void_p, ctypes.c_int]
            s.SDL_GameControllerSetSensorEnabled.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
            s.SDL_GameControllerGetSensorData.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.POINTER(ctypes.c_float), ctypes.c_int]
            s.SDL_GameControllerClose.argtypes = [ctypes.c_void_p]
            self.gc = s.SDL_GameControllerOpen(index)
            if not self.gc:
                return
            if s.SDL_GameControllerHasSensor(self.gc, SDL_SENSOR_GYRO) and \
                    s.SDL_GameControllerSetSensorEnabled(self.gc, SDL_SENSOR_GYRO, 1) == 0:
                self.ok = True
            self.buf = (ctypes.c_float * 3)()
        except (AttributeError, OSError):         # an SDL older than 2.0.14 has no sensors
            self.ok = False

    def read(self):
        if not self.ok:
            return None
        if self.sdl.SDL_GameControllerGetSensorData(self.gc, SDL_SENSOR_GYRO, self.buf, 3) != 0:
            return None
        return tuple(self.buf)

    def close(self):
        if self.gc:
            try:
                if self.ok:
                    self.sdl.SDL_GameControllerSetSensorEnabled(self.gc, SDL_SENSOR_GYRO, 0)
                self.sdl.SDL_GameControllerClose(self.gc)   # only our extra reference: pygame's stays open
            except (AttributeError, OSError):
                pass
        self.gc = None; self.ok = False
