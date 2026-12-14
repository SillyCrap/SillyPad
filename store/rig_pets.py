"""Rigs and animates the 3D pets for SillyPad (Blender 4.2, run headless):

    blender -b --python store/rig_pets.py -- <in.glb> <out.glb> stiffles|larry

Builds a four-legged skeleton from a few landmarks measured on the model, skins the mesh with
smooth distance-based weights (legs only take the leg vertices, so the belly doesn't follow a
leg), keyframes the animations the app plays, and exports an animated GLB.
"""
import math
import sys

import bpy
import numpy as np
from mathutils import Vector

# Landmarks per character (Blender coordinates after glTF import: Z up, the head towards -Y).
CHARACTERS = {
    "stiffles": dict(
        floor=-0.86, belly=-0.42,
        hips=(0, 0.56, -0.12), chest=(0, -0.10, -0.08),
        neck=((0, -0.22, 0.02), (0, -0.52, 0.30)), head_tip=(0, -0.92, 0.18),
        tail=((0, 0.74, 0.00), (0, 0.95, 0.16)),
        extra=None,
        # Everything above his back (the horns arching over it, the hat, the ears) is solid with the head:
        # otherwise the back half of the horns follows the body and stretches, dragging the bell.
        head_rigid=lambda co: co[:, 2] > 0.32,
        # the lower jaw: hinge at the back of the mouth, which vertices move with it
        jaw=((0, -0.62, 0.08), (0, -0.88, 0.0), lambda co: (co[:, 1] < -0.6) & (co[:, 2] < 0.07) & (co[:, 2] > -0.4) & (np.abs(co[:, 0]) < 0.24)),
        # Parts that swing on their own in the app (spring physics on these bones), found by texture colour + place.
        jiggle=[
            ("bell", "head", lambda co, c: brass(c) & (co[:, 1] > 0.2) & (co[:, 2] > 0.15), "top"),
            ("tongue", "jaw", lambda co, c: pink(c) & (co[:, 1] < -0.72) & (co[:, 2] < 0.12), "back"),
        ],
    ),
    "larry": dict(
        floor=-0.95, belly=-0.44,
        hips=(0, 0.36, -0.12), chest=(0, -0.22, -0.10),
        neck=((0, -0.30, 0.10), (0, -0.48, 0.58)), head_tip=(0, -0.90, 0.47),
        tail=((0, 0.52, 0.02), (0, 0.72, 0.06)),
        extra=None,
        jaw=((0, -0.58, 0.43), (0, -0.82, 0.36), lambda co: (co[:, 1] < -0.58) & (co[:, 2] < 0.42) & (co[:, 2] > 0.26) & (np.abs(co[:, 0]) < 0.2)),
        jiggle=[
            ("mug", "tail", lambda co, c: (co[:, 1] > 0.74) & (co[:, 2] < -0.03), "top"),   # the Llama Squad mug, on its rope
            ("scarf", "chest", lambda co, c: red(c) & (co[:, 1] < -0.25) & (co[:, 2] < 0.02), "top"),
            ("tongue", "jaw", lambda co, c: pink(c) & (co[:, 1] < -0.55) & (co[:, 2] > 0.15) & (co[:, 2] < 0.5), "back"),
            ("bag_L", "hips", lambda co, c: (co[:, 0] > 0.2) & (co[:, 1] > -0.05) & (co[:, 1] < 0.5) & (co[:, 2] > -0.38) & (co[:, 2] < 0.22) & ~fur(c), "top"),
            ("bag_R", "hips", lambda co, c: (co[:, 0] < -0.2) & (co[:, 1] > -0.05) & (co[:, 1] < 0.5) & (co[:, 2] > -0.38) & (co[:, 2] < 0.22) & ~fur(c), "top"),
        ],
    ),
}

FPS = 30


# Texture colour classes (r, g, b in 0..1).
def brass(c): return (c[:, 0] > 0.35) & (c[:, 2] < 0.25) & (c[:, 0] - c[:, 2] > 0.25) & (c[:, 1] > 0.2) & (c[:, 1] < c[:, 0])
def pink(c): return (c[:, 0] > 0.55) & (c[:, 1] > 0.2) & (c[:, 1] < 0.55) & (c[:, 2] > 0.25) & (c[:, 0] - c[:, 1] > 0.2)
def red(c): return (c[:, 0] > 0.35) & (c[:, 1] < 0.2) & (c[:, 2] < 0.2) & (c[:, 0] > 2 * c[:, 1])
def fur(c): return c.min(axis=1) > 0.55          # Larry's cream wool


def main_pieces(mesh, sel):
    """Keep only the part's main connected piece(s) of mesh: drops stray vertices elsewhere that just
    happen to share its colour (they would stretch into spikes when the part swings)."""
    idx = np.nonzero(sel)[0]
    if len(idx) == 0:
        return sel
    e = np.empty(len(mesh.data.edges) * 2, dtype=np.int64); mesh.data.edges.foreach_get("vertices", e); e = e.reshape(-1, 2)
    e = e[sel[e[:, 0]] & sel[e[:, 1]]]
    parent = {int(i): int(i) for i in idx}
    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]; x = parent[x]
        return x
    for a, b in e:
        ra, rb = find(int(a)), find(int(b))
        if ra != rb: parent[ra] = rb
    roots = np.array([find(int(i)) for i in idx])
    ids, counts = np.unique(roots, return_counts=True)
    keep_roots = set(ids[counts >= 0.25 * counts.max()].tolist())
    out = np.zeros_like(sel)
    out[idx[np.isin(roots, list(keep_roots))]] = True
    return out


def vertex_colours(mesh):
    """Each vertex's colour, from the base-colour texture at its UVs."""
    img = next(i for i in bpy.data.images if i.size[0] > 0)
    w, h = img.size
    px = np.empty(w * h * 4, dtype=np.float32); img.pixels.foreach_get(px); px = px.reshape(h, w, 4)
    me = mesh.data
    uv = np.empty(len(me.loops) * 2, dtype=np.float32); me.uv_layers.active.data.foreach_get("uv", uv); uv = uv.reshape(-1, 2)
    vi = np.empty(len(me.loops), dtype=np.int64); me.loops.foreach_get("vertex_index", vi)
    cols = px[np.clip((uv[:, 1] * h).astype(int), 0, h - 1), np.clip((uv[:, 0] * w).astype(int), 0, w - 1), :3]
    out = np.zeros((len(me.vertices), 3)); n = np.zeros(len(me.vertices))
    np.add.at(out, vi, cols); np.add.at(n, vi, 1)
    return out / np.maximum(n, 1)[:, None]


def measure_feet(verts, floor, height):
    """Foot positions: the lowest vertices, split front/back by a gap in Y and left/right by X."""
    low = verts[verts[:, 2] < floor + 0.10 * height]
    ys = np.sort(low[:, 1])
    gaps = np.diff(ys)
    split = (ys[np.argmax(gaps)] + ys[np.argmax(gaps) + 1]) / 2       # biggest gap between front and back feet
    feet = {}
    for name, sel in [("FL", (low[:, 1] < split) & (low[:, 0] > 0)), ("FR", (low[:, 1] < split) & (low[:, 0] <= 0)),
                      ("BL", (low[:, 1] >= split) & (low[:, 0] > 0)), ("BR", (low[:, 1] >= split) & (low[:, 0] <= 0))]:
        pts = low[sel]
        feet[name] = pts.mean(axis=0) if len(pts) else np.array([0.15 if "L" in name else -0.15, split, floor])
    return feet, split


def build(src, out, who):
    c = CHARACTERS[who]
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.import_scene.gltf(filepath=src)
    mesh = [o for o in bpy.context.scene.objects if o.type == 'MESH'][0]
    bpy.context.view_layer.objects.active = mesh
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    verts = np.array([v.co[:] for v in mesh.data.vertices])
    height = verts[:, 2].max() - verts[:, 2].min()
    feet, split = measure_feet(verts, c["floor"], height)
    print("FEET", {k: np.round(v, 3).tolist() for k, v in feet.items()})

    # --- skeleton
    arm_data = bpy.data.armatures.new(who + "_rig")
    arm = bpy.data.objects.new(who + "_rig", arm_data)
    bpy.context.scene.collection.objects.link(arm)
    bpy.context.view_layer.objects.active = arm
    bpy.ops.object.mode_set(mode='EDIT')
    eb = arm_data.edit_bones

    def bone(name, head, tail, parent=None, connect=False):
        b = eb.new(name)
        b.head, b.tail = Vector(head), Vector(tail)
        b.roll = 0
        if parent:
            b.parent = eb[parent]; b.use_connect = connect
        return b

    hips, chest = Vector(c["hips"]), Vector(c["chest"])
    bone("root", (0, (hips.y + chest.y) / 2, c["floor"]), (0, (hips.y + chest.y) / 2 - 0.2, c["floor"]))
    bone("hips", hips, hips.lerp(chest, 0.5), "root")
    bone("chest", hips.lerp(chest, 0.5), chest, "hips", True)
    bone("neck", c["neck"][0], c["neck"][1], "chest")
    bone("head", c["neck"][1], c["head_tip"], "neck", True)
    bone("jaw", c["jaw"][0], c["jaw"][1], "head")
    bone("tail", c["tail"][0], c["tail"][1], "hips")
    if c["extra"]:
        name, h, t, parent = c["extra"]
        bone(name, h, t, parent)
    knee_z = c["floor"] + (c["belly"] - c["floor"]) * 0.45
    for leg, foot in feet.items():
        parent = "chest" if leg[0] == "F" else "hips"
        top = (foot[0], foot[1], c["belly"] + 0.04)
        knee = (foot[0], foot[1] - 0.02, knee_z)
        bone(f"{leg}_upper", top, knee, parent)
        bone(f"{leg}_lower", knee, (foot[0], foot[1], c["floor"] + 0.02), f"{leg}_upper", True)
    # jiggle parts: a bone from where the part hangs (its pin) towards its middle
    colours = vertex_colours(mesh)
    jiggle = []
    for name, parent, select, pin in c.get("jiggle", []):
        sel = main_pieces(mesh, select(verts, colours))
        if sel.sum() >= 10 and name in ("bell", "mug"):
            # Hanging things: also take every bit inside the part's outline (a clapper, a rim, the rope),
            # which may be a separate piece of mesh or not quite the right colour.
            lo, hi = verts[sel].min(axis=0) - 0.015, verts[sel].max(axis=0) + 0.015
            sel = sel | (np.all((verts >= lo) & (verts <= hi), axis=1) & (verts[:, 2] > c["belly"]))
        if sel.sum() < 10:
            print("JIGGLE skipped (not found)", name); continue
        pts = verts[sel]; mid = pts.mean(axis=0)
        if pin == "top":
            pivot = np.array([mid[0], mid[1], pts[:, 2].max()])
        else:                                           # "back": the end nearest the body (largest Y)
            pivot = np.array([mid[0], pts[:, 1].max(), pts[:, 2].max()])
        tip = mid if np.linalg.norm(mid - pivot) > 0.03 else pivot + np.array([0, 0, -0.08])
        bone(name, pivot, tip, parent)
        reach = max(0.02, float(np.percentile(np.linalg.norm(pts - pivot, axis=1), 90)))
        jiggle.append((name, sel, pivot, reach))
        print("JIGGLE", name, int(sel.sum()), "verts, pin", np.round(pivot, 2).tolist())
    segments = {b.name: (np.array(b.head[:]), np.array(b.tail[:])) for b in eb}
    bpy.ops.object.mode_set(mode='OBJECT')

    # --- skin weights
    def dist_to(name, pts):
        a, b = segments[name]
        ab = b - a
        t = np.clip(((pts - a) @ ab) / (ab @ ab), 0, 1)
        return np.linalg.norm(pts - (a + t[:, None] * ab), axis=1)

    body = ["hips", "chest", "neck", "head", "tail"] + ([c["extra"][0]] if c["extra"] else [])
    n = len(verts)
    names = body + [f"{l}_{p}" for l in feet for p in ("upper", "lower")]
    D = np.stack([dist_to(nm, verts) for nm in names], axis=1)
    allowed = np.ones_like(D, dtype=bool)
    # leg vertices: below the belly, near that leg's line; they may only use their own leg (and blend into the body at the top)
    in_leg = verts[:, 2] < c["belly"] + 0.06
    leg_of = np.full(n, -1)
    leg_list = list(feet)
    xy = verts[:, :2]
    fd = np.stack([np.linalg.norm(xy - feet[l][:2], axis=1) for l in leg_list], axis=1)
    near = fd.min(axis=1) < 0.16
    leg_of[in_leg & near] = fd.argmin(axis=1)[in_leg & near]
    for j, nm in enumerate(names):
        if "_" in nm and nm.split("_")[0] in feet:
            li = leg_list.index(nm.split("_")[0])
            allowed[:, j] = leg_of == li
        elif nm in ("neck", "head"):
            allowed[:, j] = (verts[:, 1] < c["chest"][1] + 0.05) & (leg_of < 0)
        elif nm == "tail":
            allowed[:, j] = (verts[:, 1] > c["tail"][0][1] - 0.06) & (leg_of < 0)
        elif c["extra"] and nm == c["extra"][0]:
            allowed[:, j] = (verts[:, 1] > c["extra"][1][1] - 0.04) & (verts[:, 2] < c["extra"][1][2] + 0.05)
    W = np.where(allowed, 1.0 / (D ** 2 + 1e-4) ** 2, 0.0)
    # keep the 3 strongest, normalised
    top = np.argsort(-W, axis=1)[:, :3]
    keep = np.zeros_like(W, dtype=bool); np.put_along_axis(keep, top, True, axis=1)
    W = np.where(keep, W, 0.0)
    W /= np.maximum(W.sum(axis=1, keepdims=True), 1e-12)
    if c.get("head_rigid"):
        rigid = c["head_rigid"](verts) & (leg_of < 0)
        W[rigid] = 0.0
        W[rigid, names.index("head")] = 1.0
    # the lower jaw: its vertices follow the jaw, fading in from the hinge
    jaw_pivot = np.array(c["jaw"][0])
    names.append("jaw")
    kj = np.clip((jaw_pivot[1] - verts[:, 1]) / 0.06, 0.0, 1.0) * c["jaw"][2](verts)
    W = np.hstack([W * (1 - kj)[:, None], kj[:, None]])
    # jiggle parts: their vertices follow the jiggle bone, fading in from the pin so nothing tears
    # (A part belongs only to itself and what it hangs from: the bell to the head, the mug to the tail...
    # never to the body around it, or it stretches when the head moves.)
    parent_of = {name: parent for name, parent, _, _ in c.get("jiggle", [])}
    for jn, sel, pivot, reach in jiggle:
        names.append(jn)
        k = np.clip(np.linalg.norm(verts - pivot, axis=1) / (0.35 * reach), 0.0, 1.0)
        W = np.hstack([W, np.zeros((n, 1))])
        W[sel] = 0.0
        W[sel, names.index(parent_of[jn])] = 1.0 - k[sel]
        W[sel, -1] = k[sel]
    for j, nm in enumerate(names):
        g = mesh.vertex_groups.new(name=nm)
        idx = np.nonzero(W[:, j] > 0.01)[0]
        for i in idx:
            g.add([int(i)], float(W[i, j]), 'REPLACE')
    mesh.parent = arm
    mod = mesh.modifiers.new("rig", 'ARMATURE'); mod.object = arm

    # --- animations
    bpy.context.view_layer.objects.active = arm
    bpy.ops.object.mode_set(mode='POSE')
    for pb in arm.pose.bones:
        pb.rotation_mode = 'XYZ'
    leg_len = c["belly"] - c["floor"]
    animate(arm, who, leg_len, c["floor"])
    bpy.ops.object.mode_set(mode='OBJECT')

    bpy.ops.object.select_all(action='DESELECT')
    mesh.select_set(True); arm.select_set(True)
    bpy.ops.export_scene.gltf(filepath=out, export_format='GLB', use_selection=True,
                              export_animation_mode='ACTIONS', export_image_format='JPEG', export_jpeg_quality=88)
    print("EXPORTED", out, [a.name for a in bpy.data.actions])


def animate(arm, who, leg_len, floor):
    """Each animation is a loop (or one-shot) keyed bone by bone. Angles in degrees about each bone's X axis
    (swing / nod), Z (turn) or Y (twist). Directions are measured, not assumed, so nothing plays backwards."""
    pb = arm.pose.bones
    legs = ["FL", "FR", "BL", "BR"]
    fast = who == "larry"                      # Larry, Speed Scoot, runs flatter and faster
    TAU = 2 * math.pi
    S = math.sin

    def world_tail(name):
        return arm.matrix_world @ pb[name].tail

    def settle():
        bpy.context.view_layer.update()

    def reset():
        for b in pb:
            b.rotation_euler = (0, 0, 0); b.location = (0, 0, 0)

    # Which way is "forward" for a leg, and "open" for the jaw? Try a small turn and see where the tip goes.
    reset(); settle()
    foot0 = world_tail("FL_lower").y; jaw0 = world_tail("jaw").z
    pb["FL_upper"].rotation_euler.x = math.radians(20); pb["jaw"].rotation_euler.x = math.radians(20); settle()
    LEG = 1.0 if world_tail("FL_lower").y < foot0 else -1.0      # +LEG swings a foot towards the head (forward)
    JAW = 1.0 if world_tail("jaw").z < jaw0 else -1.0             # +JAW opens the mouth
    reset(); settle()

    def probe(bone, axis, tip_of, measure):
        """Turn [bone] 15 degrees about [axis] and report how [measure] (a lambda on the tip of [tip_of]) changes."""
        reset(); settle(); before = measure(world_tail(tip_of))
        setattr(pb[bone].rotation_euler, axis, math.radians(15)); settle()
        after = measure(world_tail(tip_of)); reset(); settle()
        return 1.0 if after > before else -1.0
    NECK = -probe("neck", "x", "head", lambda v: v.z)          # +NECK lowers the head
    HIP = -probe("hips", "x", "tail", lambda v: v.z)           # +HIP lowers the rear end
    CHEST = -probe("chest", "x", "neck", lambda v: v.z)        # +CHEST lowers the front end
    TAIL = probe("tail", "x", "tail", lambda v: v.z)           # +TAIL raises the tail
    SIDE = probe("neck", "z", "head", lambda v: v.x)           # +SIDE turns the head towards +X (its left)
    print("DIRECTIONS leg", LEG, "jaw", JAW, "neck", NECK, "hip", HIP, "chest", CHEST, "tail", TAIL, "side", SIDE)

    def rx(bone, deg):
        b = pb.get(bone)
        if b: b.rotation_euler.x += math.radians(deg)

    def rz(bone, deg):
        b = pb.get(bone)
        if b: b.rotation_euler.z += math.radians(deg)

    def ry(bone, deg):
        b = pb.get(bone)
        if b: b.rotation_euler.y += math.radians(deg)

    def lift(dz):                               # move the whole body up/down (root bone points along -Y: its local Z is up)
        pb["root"].location.z += dz

    def jaw(deg):
        rx("jaw", JAW * deg)

    def leg_cycle(leg, p, amp, knee, duty):
        """One leg's step: planted and pushing back at an even speed for [duty] of the cycle (so it can grip
        the ground), then lifted and swung forward with the knee folded."""
        p %= 1.0
        if p < duty:                            # stance: forward -> back, straight leg
            a = amp * (1 - 2 * p / duty)
            bend = 0.0
        else:                                   # swing: back -> forward, knee up
            q = (p - duty) / (1 - duty)
            a = amp * (-math.cos(math.pi * q))
            bend = knee * S(math.pi * q)
        rx(f"{leg}_upper", LEG * a)
        rx(f"{leg}_lower", -LEG * bend * (1 if leg[0] == "F" else -1))

    grounded = set()

    def action(name, frames, fn, ground=False):
        act = bpy.data.actions.new(name); act.use_fake_user = True
        arm.animation_data_create(); arm.animation_data.action = act
        for f in range(frames + 1):
            t = f / frames                      # 0..1 across the loop
            reset()
            fn(t)
            if ground:                          # keep the lowest hoof exactly on the floor: real ground contact
                settle()
                lowest = min(world_tail(f"{l}_lower").z for l in legs)
                lift(floor + 0.02 - lowest)
            for b in pb:
                b.keyframe_insert("rotation_euler", frame=f + 1)
                b.keyframe_insert("location", frame=f + 1)
        arm.animation_data.action = None
        if ground: grounded.add(name)

    def stride(phases, amp, knee, duty):
        """How far a planted foot travels per cycle (model units): the app plays walk/run at the speed that matches."""
        ys = []
        for k in range(21):
            reset(); leg_cycle("FL", phases[0] + duty * k / 20, amp, knee, duty); settle()
            ys.append(world_tail("FL_lower").y)
        reset(); settle()
        return abs(ys[-1] - ys[0])

    # idle: breathing, looking about (left, right, up), a little chew now and then
    def idle(t):
        rx("chest", 2 * S(TAU * t)); rz("neck", 22 * S(TAU * t)); rx("neck", -6 * S(TAU * 2 * t + 1))
        rz("head", 10 * S(TAU * t + 0.5)); ry("head", 6 * S(TAU * t))
        jaw(6 * max(0.0, S(TAU * 3 * t)) if 0.55 < t < 0.9 else 1.5)
        rz("tail", 12 * S(TAU * 2 * t)); rx("tail", 6 * S(TAU * t))
    action("idle", 90, idle, ground=True)

    # walk: diagonal pairs; the head bobs with each step; mouth slightly open
    W_AMP, W_KNEE, W_DUTY = 22, 38, 0.62
    def walk(t):
        for leg, ph in zip(legs, [0, 0.5, 0.5, 0]):
            leg_cycle(leg, t + ph, W_AMP, W_KNEE, W_DUTY)
        rx("neck", 7 * S(TAU * 2 * t)); rx("head", -4 * S(TAU * 2 * t + 0.6)); rz("neck", 5 * S(TAU * t))
        jaw(3 + 2 * S(TAU * 2 * t)); rz("tail", 10 * S(TAU * t)); rx("chest", 2 * S(TAU * 2 * t))
    action("walk", 32, walk, ground=True)

    # run (zoomies): a gallop, neck stretched out, mouth open, ears back
    R_AMP, R_KNEE, R_DUTY = (40 if fast else 34), 60, 0.42
    def run(t):
        for leg, ph in zip(legs, [0, 0.1, 0.5, 0.6]):
            leg_cycle(leg, t + ph, R_AMP, R_KNEE, R_DUTY)
        rx("chest", 7 * S(TAU * t)); rx("hips", -7 * S(TAU * t))
        rx("neck", -12 + 9 * S(TAU * t + 0.8)); rx("head", 6 * S(TAU * t + 1.6))
        jaw(14 + 8 * S(TAU * t)); rx("tail", 25); rz("tail", 10 * S(TAU * t))
    action("run", 16 if fast else 20, run, ground=True)

    # hop: crouch, spring, tuck, land (one-shot); mouth open in the air
    def hop(t):
        crouch = max(0.0, 1 - abs(t - 0.1) / 0.1) + max(0.0, 1 - abs(t - 0.9) / 0.1)
        air = max(0.0, S(math.pi * min(1.0, max(0.0, (t - 0.2) / 0.6))))
        for leg in legs:
            rx(f"{leg}_upper", LEG * (25 if leg[0] == "F" else -25) * air - LEG * 8 * crouch)
            rx(f"{leg}_lower", -LEG * (45 if leg[0] == "F" else -45) * air + LEG * 20 * crouch)
        lift(-0.05 * crouch * leg_len); rx("neck", -10 * air); jaw(18 * air); rx("tail", 25 * air)
    action("hop", 24, hop)

    # eat: head down to the ground, really chewing
    def eat(t):
        rx("neck", 40); rx("head", 20 + 5 * S(TAU * 3 * t)); jaw(4 + 14 * max(0.0, S(TAU * 3 * t)))
        rz("head", 6 * S(TAU * 1.5 * t)); rz("tail", 14 * S(TAU * 2 * t))
    action("eat", 36, eat, ground=True)

    # scratch: a back leg scritch-scratching, head tilted into it, mouth slack with bliss
    def scratch(t):
        rx("BL_upper", LEG * 55); rx("BL_lower", LEG * (40 + 35 * S(TAU * t))); rz("neck", 22); ry("head", 18)
        jaw(10); rx("head", -8)
    action("scratch", 12, scratch, ground=True)

    # sleep: legs folded underneath, chin on the ground, slow breaths, mouth just open
    def sleep(t):
        for leg in legs:
            rx(f"{leg}_upper", -LEG * 70 if leg[0] == "F" else LEG * 70)
            rx(f"{leg}_lower", LEG * 140 if leg[0] == "F" else -LEG * 140)
        lift(-0.5 * leg_len); rx("neck", 45); rx("head", 20); rx("chest", 2 * S(TAU * t)); rz("tail", 20)
        jaw(3 + 2 * S(TAU * t))
    action("sleep", 90, sleep)

    # held: dangling, legs paddling, yelling
    def held(t):
        for i, leg in enumerate(legs):
            rx(f"{leg}_upper", LEG * 35 * S(TAU * (t + i * 0.25)))
            rx(f"{leg}_lower", LEG * 30 * max(0.0, S(TAU * (t + i * 0.25))))
        rz("tail", 30 * S(TAU * 2 * t)); rx("neck", -14 + 6 * S(TAU * t)); rz("head", 14 * S(TAU * t))
        jaw(16 + 10 * S(TAU * 2 * t)); rx("mug", 40 * S(TAU * t))
    action("held", 18, held)

    # startled: legs splayed out, head thrown back, mouth wide (one-shot, holds)
    def startled(t):
        k = min(1.0, t / 0.25)
        for leg in legs:
            rx(f"{leg}_upper", LEG * (25 if leg[0] == "F" else -25) * k); ry(f"{leg}_upper", (15 if "L" in leg else -15) * k)
        rx("neck", -28 * k); rx("head", -15 * k); jaw(30 * k); rx("tail", 40 * k)
        lift(0.04 * k * (1 + 0.3 * S(TAU * 4 * t)))
    action("startled", 20, startled)

    # laugh: rocking back, head shaking, jaw flapping
    def laugh(t):
        rx("neck", -18); rz("head", 14 * S(TAU * t)); rx("chest", 4 * S(TAU * 2 * t))
        jaw(8 + 16 * abs(S(TAU * 2 * t))); rz("tail", 20 * S(TAU * 2 * t))
    action("laugh", 12, laugh, ground=True)

    # happy: big tail wag, bouncy head, a bleat or two
    def happy(t):
        rz("tail", 35 * S(TAU * t)); rx("neck", -6 + 8 * S(TAU * 2 * t)); rz("head", 8 * S(TAU * t))
        jaw(18 * max(0.0, S(TAU * 2 * t)))
    action("happy", 20, happy, ground=True)

    # dizzy: head going round in circles, wobbly legs, mouth hanging open
    def dizzy(t):
        rz("neck", 18 * S(TAU * t)); rx("neck", 15 * math.cos(TAU * t)); rz("head", 12 * S(TAU * t)); jaw(12)
        for i, leg in enumerate(legs):
            rz(f"{leg}_upper", 6 * S(TAU * t + i))
    action("dizzy", 40, dizzy, ground=True)

    # ---- more things to do (2.2): on their own, and with each other

    # sit: back end down on folded hind legs, front legs straight, head up, slow tail sweep
    def sit(t):
        for leg in ("BL", "BR"):
            rx(f"{leg}_upper", LEG * 55); rx(f"{leg}_lower", -LEG * 95)
        rx("hips", HIP * 28); rx("chest", -CHEST * 8); lift(-0.32 * leg_len)
        rx("neck", -NECK * 10 + 3 * S(TAU * t)); rz("head", 8 * S(TAU * t)); rz("tail", 10 * S(TAU * t)); jaw(2)
        rx("chest", 1.5 * S(TAU * 2 * t))
    action("sit", 60, sit)

    # shake: a wet-dog shake from nose to tail
    def shake(t):
        e = S(math.pi * t)                                     # ramp in and out
        w = S(TAU * 4 * t) * e
        ry("chest", 22 * w); ry("hips", -18 * w); rz("neck", 22 * w); ry("head", -25 * w)
        rz("tail", 35 * S(TAU * 4 * t + 1) * e); jaw(8 * e); lift(0.01 * abs(w))
    action("shake", 24, shake, ground=True)

    # sneeze: ah... ah... CHOO!
    def sneeze(t):
        if t < 0.55:
            k = t / 0.55
            rx("neck", -NECK * 18 * k); rx("head", -NECK * 12 * k); jaw(6 + 14 * k)
        else:
            k = max(0.0, 1 - (t - 0.55) / 0.45)
            rx("neck", NECK * 28 * k); rx("head", NECK * 14 * k); jaw(4 * k); lift(-0.01 * k)
    action("sneeze", 28, sneeze, ground=True)

    # rear: up on the back legs, front hooves paddling, head high
    def rear(t):
        k = min(1.0, t / 0.3)
        rx("hips", HIP * 32 * k)                               # pivoting at the hips: rear down = front up
        for i, leg in enumerate(("FL", "FR")):
            rx(f"{leg}_upper", LEG * (40 + 25 * S(TAU * 2 * t + i * 3)) * k); rx(f"{leg}_lower", -LEG * 50 * k)
        rx("neck", -NECK * 15 * k); jaw(14 * k); rz("tail", 25 * S(TAU * 3 * t))
    action("rear", 30, rear, ground=True)

    # groom: head turned right round, licking a flank
    def groom(t):
        rz("neck", SIDE * 65); rx("neck", NECK * 18); rz("head", SIDE * 35); rx("head", NECK * 10 + 6 * S(TAU * 3 * t))
        jaw(5 + 7 * max(0.0, S(TAU * 3 * t))); rz("chest", SIDE * 8); rz("tail", 8 * S(TAU * t))
    action("groom", 36, groom, ground=True)

    # playbow: front end down, rear up, tail going: "play with me!"
    def playbow(t):
        rx("chest", CHEST * 22); rx("hips", -HIP * 10)
        for leg in ("FL", "FR"):
            rx(f"{leg}_upper", LEG * 40); rx(f"{leg}_lower", -LEG * 35)
        rx("neck", -NECK * 12); rz("head", 12 * S(TAU * t)); jaw(10 + 6 * S(TAU * 2 * t))
        rz("tail", 40 * S(TAU * 3 * t)); rx("tail", TAIL * 25)
    action("playbow", 24, playbow, ground=True)

    # spit: wind up, then a big forward thrust with the mouth open
    def spit(t):
        if t < 0.45:
            k = t / 0.45
            rx("neck", -NECK * 16 * k); rx("head", -NECK * 8 * k); jaw(-1)
        else:
            k = max(0.0, 1 - (t - 0.45) / 0.55)
            rx("neck", NECK * 18 * k); rx("head", NECK * 10 * k); jaw(16 * k)
    action("spit", 24, spit, ground=True)

    # headbutt: a charge with the head down, horns first
    def headbutt(t):
        for leg, ph in zip(legs, [0, 0.1, 0.5, 0.6]):
            leg_cycle(leg, t + ph, R_AMP, R_KNEE, R_DUTY)
        rx("neck", NECK * 32); rx("head", NECK * 14); rx("chest", CHEST * 6); jaw(6); rx("tail", TAIL * 20)
    action("headbutt", 16 if fast else 20, headbutt, ground=True)

    # wave: "hi!" with a front hoof
    def wave(t):
        rx("FL_upper", LEG * 75); rx("FL_lower", -LEG * 30); rz("FL_upper", 22 * S(TAU * 2 * t))
        rx("hips", HIP * 6); rz("neck", -SIDE * 10); rz("head", 10 * S(TAU * t)); jaw(10 + 6 * S(TAU * 2 * t))
        rz("tail", 25 * S(TAU * 2 * t))
    action("wave", 30, wave, ground=True)

    # tailchase: curled round after its own tail (the app spins them round meanwhile)
    def tailchase(t):
        for leg, ph in zip(legs, [0, 0.5, 0.5, 0]):
            leg_cycle(leg, t + ph, W_AMP, W_KNEE, W_DUTY)
        rz("neck", SIDE * 40); rz("chest", SIDE * 14); rz("hips", -SIDE * 14); rz("tail", SIDE * 45)
        rx("neck", NECK * 10); jaw(12 + 8 * S(TAU * 2 * t))
    action("tailchase", 16, tailchase, ground=True)

    # yawn: neck stretched up, mouth wide
    def yawn(t):
        k = S(math.pi * t)
        rx("neck", -NECK * 18 * k); rx("head", -NECK * 12 * k); jaw(34 * k); rx("chest", -CHEST * 4 * k)
    action("yawn", 40, yawn, ground=True)

    # sniff: nose to the ground, twitching
    def sniff(t):
        rx("neck", NECK * 32); rx("head", NECK * (12 + 4 * S(TAU * 4 * t))); jaw(2); rz("head", 8 * S(TAU * t))
        for leg, ph in zip(legs, [0, 0.5, 0.5, 0]):
            leg_cycle(leg, t + ph, W_AMP * 0.4, W_KNEE * 0.5, W_DUTY)
        rz("tail", 10 * S(TAU * 2 * t))
    action("sniff", 32, sniff, ground=True)

    # dance: bouncing to the beat, head bopping, stepping side to side
    def dance(t):
        b = abs(S(TAU * t))
        lift(0.025 * b); rx("neck", NECK * 10 * S(TAU * 2 * t)); rz("head", 12 * S(TAU * t)); jaw(10 * b)
        for i, leg in enumerate(legs):
            rx(f"{leg}_upper", LEG * 12 * S(TAU * t + (i % 2) * math.pi))
        rz("tail", 30 * S(TAU * 2 * t)); ry("chest", 8 * S(TAU * t))
    action("dance", 16, dance)

    print("STRIDE walk", round(stride([0], W_AMP, W_KNEE, W_DUTY), 4), "frames", 32,
          "run", round(stride([0], R_AMP, R_KNEE, R_DUTY), 4), "frames", 16 if fast else 20)


if __name__ == "__main__":
    a = sys.argv[sys.argv.index("--") + 1:]
    build(a[0], a[1], a[2])
