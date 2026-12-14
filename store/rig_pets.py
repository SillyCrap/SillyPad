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
        # Parts that swing on their own in the app (spring physics on these bones), found by texture colour + place.
        jiggle=[
            ("bell", "head", lambda co, c: brass(c) & (co[:, 1] > 0.2) & (co[:, 2] > 0.15), "top"),
            ("tongue", "head", lambda co, c: pink(c) & (co[:, 1] < -0.72) & (co[:, 2] < 0.12), "back"),
        ],
    ),
    "larry": dict(
        floor=-0.95, belly=-0.44,
        hips=(0, 0.36, -0.12), chest=(0, -0.22, -0.10),
        neck=((0, -0.30, 0.10), (0, -0.48, 0.58)), head_tip=(0, -0.90, 0.47),
        tail=((0, 0.52, 0.02), (0, 0.72, 0.06)),
        extra=None,
        jiggle=[
            ("mug", "tail", lambda co, c: (co[:, 1] > 0.74) & (co[:, 2] < -0.03), "top"),   # the Llama Squad mug, on its rope
            ("scarf", "chest", lambda co, c: red(c) & (co[:, 1] < -0.25) & (co[:, 2] < 0.02), "top"),
            ("tongue", "head", lambda co, c: pink(c) & (co[:, 1] < -0.55) & (co[:, 2] > 0.15) & (co[:, 2] < 0.5), "back"),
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
    # jiggle parts: their vertices follow the jiggle bone, fading in from the pin so nothing tears
    for jn, sel, pivot, reach in jiggle:
        names.append(jn)
        k = np.clip(np.linalg.norm(verts - pivot, axis=1) / (0.35 * reach), 0.0, 1.0) * sel
        W = np.hstack([W * (1 - k)[:, None], k[:, None]])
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
    animate(arm, who, leg_len)
    bpy.ops.object.mode_set(mode='OBJECT')

    bpy.ops.object.select_all(action='DESELECT')
    mesh.select_set(True); arm.select_set(True)
    bpy.ops.export_scene.gltf(filepath=out, export_format='GLB', use_selection=True,
                              export_animation_mode='ACTIONS', export_image_format='JPEG', export_jpeg_quality=88)
    print("EXPORTED", out, [a.name for a in bpy.data.actions])


def animate(arm, who, leg_len):
    """Each animation is a loop (or one-shot) keyed bone by bone. Angles in degrees, about the bone's X (nod / swing)."""
    pb = arm.pose.bones
    legs = ["FL", "FR", "BL", "BR"]
    fast = who == "larry"                      # Larry, Speed Scoot, runs flatter and faster

    def action(name, frames, fn):
        act = bpy.data.actions.new(name); act.use_fake_user = True
        arm.animation_data_create(); arm.animation_data.action = act
        for f in range(frames + 1):
            t = f / frames                      # 0..1 across the loop
            for b in pb:                        # reset, then pose
                b.rotation_euler = (0, 0, 0); b.location = (0, 0, 0)
            fn(t)
            for b in pb:
                b.keyframe_insert("rotation_euler", frame=f + 1)
                b.keyframe_insert("location", frame=f + 1)
        arm.animation_data.action = None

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

    S = math.sin; TAU = 2 * math.pi

    def step(t, amp, bend, phases):
        for leg, ph in zip(legs, phases):
            a = S(TAU * (t + ph))
            rx(f"{leg}_upper", amp * a)
            rx(f"{leg}_lower", -bend * max(0.0, math.cos(TAU * (t + ph))))   # knee folds while the leg swings forward

    # idle: breathing, a slow look about, tail flick
    action("idle", 60, lambda t: (rx("chest", 2 * S(TAU * t)), rx("neck", 4 * S(TAU * t + 1)), rz("head", 6 * S(TAU * t)),
                                  rz("tail", 12 * S(TAU * 2 * t)), rx("mug", 6 * S(TAU * t)) if who == "larry" else None))
    # walk: diagonal pairs
    action("walk", 30, lambda t: (step(t, 24, 30, [0, 0.5, 0.5, 0]), lift(0.012 * abs(S(TAU * t))),
                                  rx("neck", 4 * S(TAU * 2 * t)), rz("tail", 10 * S(TAU * t)), rx("mug", 15 * S(TAU * t))))
    # run (zoomies): a gallop, front pair then back pair, back flexing
    action("run", 16 if fast else 20, lambda t: (step(t, 42 if fast else 36, 45, [0, 0.08, 0.5, 0.58]),
                                                 rx("chest", 6 * S(TAU * t)), rx("hips", -6 * S(TAU * t)),
                                                 lift(0.03 * max(0.0, S(TAU * t))), rx("neck", -8 + 6 * S(TAU * t)),
                                                 rx("tail", 20), rx("mug", 35 * S(TAU * t))))
    # hop: crouch, spring, tuck, land (one-shot)
    def hop(t):
        crouch = max(0.0, 1 - abs(t - 0.1) / 0.1) + max(0.0, 1 - abs(t - 0.9) / 0.1)
        air = max(0.0, S(math.pi * min(1.0, max(0.0, (t - 0.2) / 0.6))))
        for leg in legs:
            rx(f"{leg}_upper", (-30 if leg[0] == "F" else 30) * air + 10 * crouch)
            rx(f"{leg}_lower", (50 if leg[0] == "F" else -50) * air - 25 * crouch)
        lift(-0.05 * crouch * leg_len); rx("neck", -10 * air); rx("tail", 25 * air)
    action("hop", 24, hop)
    # eat: head down to the ground, chewing
    action("eat", 30, lambda t: (rx("neck", 38), rx("head", 22 + 6 * S(TAU * 3 * t)), rz("tail", 14 * S(TAU * 2 * t))))
    # scratch: a back leg scritch-scratching, head tilted into it
    action("scratch", 12, lambda t: (rx("BL_upper", -55), rx("BL_lower", 40 + 35 * S(TAU * t)), rz("neck", 18), ry("head", 15),
                                     lift(-0.03 * leg_len)))
    # sleep: legs folded underneath, chin on the ground, slow breaths
    def sleep(t):
        for leg in legs:
            rx(f"{leg}_upper", 70 if leg[0] == "F" else -70)
            rx(f"{leg}_lower", -140 if leg[0] == "F" else 140)
        lift(-0.5 * leg_len); rx("neck", 45); rx("head", 20); rx("chest", 2 * S(TAU * t)); rz("tail", 20)
    action("sleep", 90, sleep)
    # held: dangling, legs paddling, tail going
    action("held", 18, lambda t: ([rx(f"{leg}_upper", 35 * S(TAU * (t + i * 0.25))) for i, leg in enumerate(legs)],
                                  [rx(f"{leg}_lower", 30 * max(0.0, S(TAU * (t + i * 0.25)))) for i, leg in enumerate(legs)],
                                  rz("tail", 30 * S(TAU * 2 * t)), rx("neck", -12), rz("head", 10 * S(TAU * t)), rx("mug", 40 * S(TAU * t))))
    # startled: legs splayed out, head back, tail up (one-shot, holds)
    def startled(t):
        k = min(1.0, t / 0.25)
        for leg in legs:
            rx(f"{leg}_upper", (-35 if leg[0] == "F" else 35) * k); ry(f"{leg}_upper", (15 if "L" in leg else -15) * k)
        rx("neck", -25 * k); rx("head", -15 * k); rx("tail", 40 * k); lift(0.04 * k * (1 + 0.3 * S(TAU * 4 * t)))
    action("startled", 20, startled)
    # laugh: rocking back, head shaking
    action("laugh", 12, lambda t: (rx("neck", -15), rz("head", 14 * S(TAU * t)), rx("chest", 4 * S(TAU * 2 * t)),
                                   lift(0.01 * abs(S(TAU * t))), rz("tail", 20 * S(TAU * 2 * t))))
    # happy: big tail wag, bouncy head
    action("happy", 16, lambda t: (rz("tail", 35 * S(TAU * t)), rx("neck", 6 * S(TAU * 2 * t)), lift(0.006 * abs(S(TAU * 2 * t)))))
    # dizzy: head going round in circles, wobbly legs
    action("dizzy", 40, lambda t: (rz("neck", 15 * S(TAU * t)), rx("neck", 15 * math.cos(TAU * t)), rz("head", 10 * S(TAU * t)),
                                   [rz(f"{leg}_upper", 6 * S(TAU * t + i)) for i, leg in enumerate(legs)]))


if __name__ == "__main__":
    a = sys.argv[sys.argv.index("--") + 1:]
    build(a[0], a[1], a[2])
