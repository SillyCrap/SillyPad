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

def inside(co, x0, x1, y0, y1, z0, z1):
    return (co[:, 0] > x0) & (co[:, 0] < x1) & (co[:, 1] > y0) & (co[:, 1] < y1) & (co[:, 2] > z0) & (co[:, 2] < z1)


def bell_and_string(co, c):
    """Stiffles' bell and the string it hangs from, up to where it's tied on the horn (the horn isn't brass)."""
    box = inside(co, -0.08, 0.32, 0.14, 0.5, 0.26, 0.71)
    return box & (brass(c) | (co[:, 2] < 0.6))        # in the bell's own height, the clapper and rim count too


def mug_and_strap(co, c):
    """Larry's mug (grey metal, its bright highlights and white lettering) and the strap it hangs by, not his wool."""
    box = inside(co, -0.42, -0.04, 0.5, 0.93, -0.5, 0.0)
    wide = inside(co, -0.47, 0.03, 0.45, 0.98, -0.55, 0.04)       # the handle and rim poke out of the box
    neutral = wide & (c.max(1) - c.min(1) < 0.12)
    core = neutral & box & (c.min(1) < 0.5)
    brown = box & (c[:, 0] > c[:, 2] + 0.1) & (c.min(1) < 0.45)
    g = co[core]
    def near(mask, r):
        out = np.zeros(len(co), bool)
        for i in np.nonzero(mask)[0]:
            if np.min(np.sum((g - co[i]) ** 2, axis=1)) < r * r: out[i] = True
        return out
    shiny = near(neutral & ~core, 0.03)                    # the metal's highlights, however bright
    letters = near(box & (c.min(1) > 0.5) & ~neutral & (co[:, 0] < -0.18), 0.015)
    return core | shiny | brown | letters


def drool_on_tongue(co, c):
    """Stiffles' sculpted drip of drool: pale, hanging below the tip of his tongue. Stuck there, it looked like a
    tooth on his tongue (drool is the app's job, as it comes and goes)."""
    tongue = pink(c) & (co[:, 1] < -0.72) & (co[:, 2] < 0.0)
    if not tongue.any():
        return np.zeros(len(co), bool)
    tip = co[tongue][np.argmin(co[tongue][:, 2])]
    return (c.min(axis=1) > 0.5) & (co[:, 2] < tip[2] + 0.015) & (np.hypot(co[:, 0] - tip[0], co[:, 1] - tip[1]) < 0.05)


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
        remove=drool_on_tongue,
        # the lower jaw: hinge at the back of the mouth, which vertices move with it
        # (his big upper front teeth hang down to z 0.03: they stay with the head; the lower jaw is all below 0.01)
        jaw=((0, -0.62, 0.08), (0, -0.88, 0.0), lambda co: (co[:, 1] < -0.6) & (co[:, 2] < 0.014) & (co[:, 2] > -0.4) & (np.abs(co[:, 0]) < 0.24)),
        # between the teeth (lower ones end at -0.005, upper ones start at 0.016) the lips blend, so they
        # stretch as the mouth opens instead of tearing into a flap
        jaw_soft=(-0.005, 0.014),
        # Parts that swing on their own in the app (spring physics on these bones), found by texture colour + place.
        # The eyes (measured on front and side views): centre, radius, which way the pupil looks, and where the
        # upper lid rests (its edge, degrees above the line of sight). Lids and brows are added on top (make_face).
        # (the direction is the way the eye faces out of the head, not where its pupil looks: his right eye's
        # pupil looks off to the side, but its lid still comes down over the front)
        eyes=[("L", (0.05, -0.70, 0.40), 0.092, (0.15, -1.0, 0.0), 62),
              ("R", (-0.17, -0.645, 0.375), 0.09, (-0.6, -0.8, 0.0), 62)],
        lid_colour=(0.40, 0.28, 0.44), brow_colour=(0.16, 0.10, 0.07), brow_height=1.45,   # purple, like the rims of his eyes
        lid_reach=112,                       # big bulging eyes: lids wrap well round
        jiggle=[
            ("bell", "head", bell_and_string, "highest"),        # hangs from its string, tied to the horn
            # (the inside of his upper lip is the same pink: the tongue never reaches above his upper teeth)
            ("tongue", "jaw", lambda co, c: pink(c) & (co[:, 1] < -0.72) & (co[:, 2] < 0.0), "back"),
        ],
    ),
    "larry": dict(
        floor=-0.95, belly=-0.44,
        hips=(0, 0.36, -0.12), chest=(0, -0.22, -0.10),
        neck=((0, -0.30, 0.10), (0, -0.48, 0.58)), head_tip=(0, -0.90, 0.47),
        tail=((0, 0.52, 0.02), (0, 0.72, 0.06)),
        extra=None,
        # (his upper buck teeth sit at the very front, past where the lower jaw ends: they stay with the head)
        jaw=((0, -0.58, 0.43), (0, -0.82, 0.36), lambda co: (co[:, 1] < -0.58) & (co[:, 1] > -0.835) & (co[:, 2] < 0.42) & (co[:, 2] > 0.26) & (np.abs(co[:, 0]) < 0.24)),
        # his own sculpted lids are heavy (half shut, purple): the new ones rest just above them and close the rest
        eyes=[("L", (0.03, -0.68, 0.585), 0.07, (0.2, -1.0, 0.0), 22),
              ("R", (-0.175, -0.65, 0.58), 0.066, (-0.45, -0.9, 0.0), 22)],
        lid_colour=(0.38, 0.31, 0.58), brow_colour=(0.30, 0.22, 0.15), brow_height=1.08,   # under the goggles: on his lids
        # deep-set eyes under heavy lids: shallow lids (a deep bowl swings out past his face); they only have to
        # close over the slit that shows
        lid_style="curtain",
        jiggle=[
            ("mug", "hips", mug_and_strap, "highest"),           # the Llama Squad mug, hanging by its strap from his side
            ("scarf", "chest", lambda co, c: red(c) & (co[:, 1] < -0.25) & (co[:, 2] < 0.02), "top"),
            ("tongue", "jaw", lambda co, c: pink(c) & (co[:, 1] < -0.55) & (co[:, 2] > 0.15) & (co[:, 2] < 0.41), "back"),
        ],
        # Solid with a body bone, never swinging: the saddlebags are strapped down to his hips (swinging, they
        # tore away from the saddle and straps they're buckled to; skinned like the body, they stretched).
        solid=[
            ("hips", lambda co, c: (np.abs(co[:, 0]) > 0.2) & (co[:, 1] > -0.05) & (co[:, 1] < 0.5) & (co[:, 2] > -0.38) & (co[:, 2] < 0.22) & ~fur(c)),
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


TEXTURE = None


def make_gloves(arm, leg_len):
    """Red boxing gloves with white cuffs, one on each front hoof, riding the front hoof bones
    ("glove_L" on FL_hoof, "glove_R" on FR_hoof). Hidden in the app until a boxing match."""
    import mathutils
    red = bpy.data.materials.new("glove_red"); red.use_nodes = True
    bsdf = red.node_tree.nodes["Principled BSDF"]
    bsdf.inputs["Base Color"].default_value = (0.75, 0.04, 0.04, 1); bsdf.inputs["Roughness"].default_value = 0.35
    white = bpy.data.materials.new("glove_cuff"); white.use_nodes = True
    white.node_tree.nodes["Principled BSDF"].inputs["Base Color"].default_value = (0.92, 0.92, 0.88, 1)
    out = []
    bpy.ops.object.mode_set(mode='OBJECT')
    if arm.animation_data:
        arm.animation_data.action = None
    for b in arm.pose.bones:                    # attach them to the bones at rest, not in the last clip's pose
        b.rotation_euler = (0, 0, 0); b.location = (0, 0, 0); b.scale = (1, 1, 1)
    bpy.context.view_layer.update()
    for side, bone in (("L", "FL_hoof"), ("R", "FR_hoof")):
        pb = arm.pose.bones[bone]
        tip = arm.matrix_world @ pb.bone.tail_local
        r = 0.23 * leg_len
        bpy.ops.mesh.primitive_uv_sphere_add(segments=20, ring_count=12, radius=r, location=tip + mathutils.Vector((0, -0.2 * r, 0.25 * r)))
        fist = bpy.context.object; fist.scale = (0.9, 1.15, 1.0)
        fist.data.materials.append(red)
        bpy.ops.mesh.primitive_cylinder_add(vertices=16, radius=0.62 * r, depth=0.45 * r, location=tip + mathutils.Vector((0, 0, 1.05 * r)))
        cuff = bpy.context.object; cuff.data.materials.append(white)
        bpy.ops.object.select_all(action='DESELECT')
        fist.select_set(True); cuff.select_set(True); bpy.context.view_layer.objects.active = fist
        bpy.ops.object.join()
        bpy.ops.object.transform_apply(location=False, rotation=False, scale=True)
        g = bpy.context.object; g.name = f"glove_{side}"; g.data.name = f"glove_{side}"
        mw = g.matrix_world.copy()
        g.parent = arm; g.parent_type = 'BONE'; g.parent_bone = bone
        g.matrix_world = mw
        out.append(g)
    bpy.ops.object.select_all(action='DESELECT')
    return out


def fit_eye(mesh, ctr, r, gaze):
    """The eye as the face shows it: sample its surface from the front (a grid of rays straight back onto it) and
    fit a sphere to those points. Gives its true centre and size (the measured "centre" can be on its surface,
    as on Larry's deep-set eyes, where a lid around it would swing out in front of his face)."""
    import mathutils
    C = mathutils.Vector(ctr)
    g = mathutils.Vector(gaze).normalized()
    h = g.cross(mathutils.Vector((0, 0, 1))).normalized(); u = h.cross(g)
    pts = []
    for i in range(-10, 11):
        for j in range(-10, 11):
            a, b = i / 10 * r * 0.85, j / 10 * r * 0.85
            if a * a + b * b > (r * 0.85) ** 2:
                continue
            o = C + g * 0.5 + h * a + u * b
            ok, loc, _n, _f = mesh.ray_cast(o, -g, distance=1.0)
            if ok and (loc - C).length < r * 1.6:
                pts.append(np.array(loc[:]))
    if len(pts) < 30:
        return ctr, r
    P = np.array(pts)
    A = np.hstack([2 * P, np.ones((len(P), 1))]); bb = (P ** 2).sum(axis=1)
    sol, *_ = np.linalg.lstsq(A, bb, rcond=None)
    cc = sol[:3]; rr = float(np.sqrt(max(1e-9, sol[3] + cc @ cc)))
    if not (0.6 * r < rr < 2.0 * r):                  # not a sensible eyeball: keep what was measured
        return ctr, r
    far = float(np.percentile(np.linalg.norm(P - cc, axis=1), 98))      # its furthest point, so nothing pokes out
    return tuple(cc), max(rr, far)


def island_of(mesh, start):
    """The vertices connected to [start] (its piece of the mesh, across texture seams too), or None if it's huge."""
    co = np.array([v.co[:] for v in mesh.data.vertices])
    _, weld = np.unique(np.round(co, 5), axis=0, return_inverse=True); weld = weld.ravel()
    e = np.array([ed.vertices[:] for ed in mesh.data.edges])
    parent = np.arange(weld.max() + 1)
    def find(x):
        while parent[x] != x:
            parent[x] = parent[parent[x]]; x = parent[x]
        return x
    for a, b in weld[e]:
        ra, rb = find(a), find(b)
        if ra != rb: parent[ra] = rb
    root = find(weld[start])
    members = np.array([i for i in range(len(co)) if find(weld[i]) == root])
    return members if len(members) < len(co) * 0.3 else None


def rim_texture(me, head, C, R, n_cap):
    """Skin the lid with the face's own texture: each point of the lid takes the texture of the purple rim skin round
    the eye in the same direction from its centre (so the lid looks like the rest of him, painted fur and shading,
    not a flat sheet). Returns the face's material for the lid to use, or None if there's no rim to copy."""
    co = np.array([v.co[:] for v in head.data.vertices]); cols = vertex_colours(head)
    hd = head.data
    uv = np.empty(len(hd.loops) * 2, dtype=np.float32); hd.uv_layers.active.data.foreach_get("uv", uv); uv = uv.reshape(-1, 2)
    vi = np.empty(len(hd.loops), dtype=np.int64); hd.loops.foreach_get("vertex_index", vi)
    vuv = np.zeros((len(co), 2)); cnt = np.zeros(len(co))
    np.add.at(vuv, vi, uv); np.add.at(cnt, vi, 1); vuv /= np.maximum(cnt, 1)[:, None]
    c3 = np.array(C[:]); d = co - c3; dist = np.linalg.norm(d, axis=1)
    purple = (cols[:, 2] - cols[:, 1] > 0.04) & (cols[:, 0] - cols[:, 1] > 0.02) & (cols.max(axis=1) < 0.8)
    rim = purple & (dist > R * 0.9) & (dist < R * 1.7)
    if rim.sum() < 20:
        return None
    rdir = d[rim] / dist[rim][:, None]; ruv = vuv[rim]
    # one small patch of that skin (just above the eye), spread smoothly over the whole lid: its painted colour and
    # fur, with no seams (picking texture point by point crossed the texture's islands and drew cracks)
    # the lightest clearly purple spot on the rim (dark plum or brown fur made the lids look bruised or muddy)
    rc = cols[rim]
    clear = (rc[:, 2] - rc[:, 1] > 0.07) & (rc[:, 0] - rc[:, 1] > 0.04)
    lum = rc @ np.array([0.3, 0.5, 0.2])
    pool = np.nonzero(clear)[0] if clear.sum() >= 5 else np.arange(len(rc))
    best = pool[np.argsort(lum[pool])[int(len(pool) * 0.85)]]      # bright, not a highlight
    centre = ruv[best]
    print("LID SKIN colour", np.round(rc[best], 2))
    lv = np.array([v.co[:] for v in me.vertices])[:n_cap] - c3
    layer = me.uv_layers.new(name="UVMap")
    for loop in me.loops:
        k = loop.vertex_index
        if k < n_cap:
            x, y, z = lv[k] / max(R, 1e-6)
            layer.data[loop.index].uv = (float(centre[0] + 0.006 * x), float(centre[1] + 0.006 * (y + z) * 0.7))
        else:
            layer.data[loop.index].uv = (float(centre[0]), float(centre[1]))
    return hd.materials[0]


def make_face(arm, who, mesh=None):
    """Upper eyelids and eyebrows, on bones of their own under the head, so the app can blink and emote.

    Each lid is a thin shell a little bigger than the eyeball: a cap of a sphere around the eye's centre, with a
    dark lash line along its edge. Turning its bone (about the bone's own Y: the eye's left-right axis) swings
    the cap's edge down over the eye. At rest the edge sits [rest] degrees above the line of sight.
    Each brow is a tapered, arched strip above the eye; its bone points along the gaze, so turning it about its
    Y tilts the brow in the face's plane, and moving it along its Z raises or lowers it.
    Prints FACE lines with what the app needs: how far each lid turns to close, and which way."""
    import mathutils
    c = CHARACTERS[who]
    if not c.get("eyes"):
        return []
    bpy.ops.object.mode_set(mode='OBJECT')
    if arm.animation_data:
        arm.animation_data.action = None
    for b in arm.pose.bones:                    # build at rest
        b.rotation_euler = (0, 0, 0); b.location = (0, 0, 0); b.scale = (1, 1, 1)
    bpy.context.view_layer.update()

    def frame(gaze):
        g = mathutils.Vector(gaze).normalized()
        h = g.cross(mathutils.Vector((0, 0, 1))).normalized()        # the eye's left-right axis
        u = h.cross(g).normalized()                                   # "up", across the eye
        return g, h, u

    def material(name, rgb, rough=0.6):
        m = bpy.data.materials.new(name); m.use_nodes = True; m.use_backface_culling = False
        bs = m.node_tree.nodes["Principled BSDF"]
        bs.inputs["Base Color"].default_value = (*rgb, 1); bs.inputs["Roughness"].default_value = rough
        return m
    lid_mat = material(f"{who}_lid", c["lid_colour"])
    lash_mat = material(f"{who}_lash", (0.05, 0.035, 0.03), 0.4)
    brow_mat = material(f"{who}_brow", c["brow_colour"], 0.8)

    # bones
    bpy.context.view_layer.objects.active = arm
    bpy.ops.object.mode_set(mode='EDIT')
    eb = arm.data.edit_bones
    fitted = {}
    for side, ctr, r, gaze, rest in c["eyes"]:
        if mesh is not None and c.get("lid_style", "shell") == "shell":
            cc, rr = fit_eye(mesh, ctr, r, gaze)
            print(f"EYE {who} {side} measured {np.round(ctr, 3).tolist()} r {r} -> fitted {np.round(cc, 3).tolist()} r {round(rr, 4)}")
            fitted[side] = (cc, rr)
    eyes = [(side, *(fitted.get(side, (ctr, r))), gaze, rest) for side, ctr, r, gaze, rest in c["eyes"]]
    for side, ctr, r, gaze, rest in eyes:
        g, h, u = frame(gaze)
        C = mathutils.Vector(ctr)
        if c.get("lid_style", "shell") == "curtain":
            top = C + u * (r * 1.0) - g * (r * 0.3)                   # the curtain grows from here, just under the skin
            b = eb.new(f"lid_{side}"); b.head = top; b.tail = top + u * 0.05; b.roll = 0; b.parent = eb["head"]
        else:
            # pointing along -h: by the right-hand rule a + turn about it brings the lid's middle down over the front
            b = eb.new(f"lid_{side}"); b.head = C; b.tail = C - h * 0.05; b.roll = 0; b.parent = eb["head"]
        bc = C + u * (r * c.get("brow_height", 1.3))
        b = eb.new(f"brow_{side}"); b.head = bc; b.tail = bc + g * 0.05; b.roll = 0; b.parent = eb["head"]
        if side in fitted:                                    # a round eyeball: it can turn in its socket (looking about)
            b = eb.new(f"eye_{side}"); b.head = C; b.tail = C + g * 0.05; b.roll = 0; b.parent = eb["head"]
    bpy.ops.object.mode_set(mode='OBJECT')
    # the eyeball's own surface follows its eye bone: points on the fitted sphere, facing out from its centre
    if mesh is not None and fitted:
        co = np.array([v.co[:] for v in mesh.data.vertices]); nm = np.array([v.normal[:] for v in mesh.data.vertices])
        for side, (cc, rr) in fitted.items():
            gz = np.array(next(e[3] for e in c["eyes"] if e[0] == side)); gz = gz / np.linalg.norm(gz)
            d = co - np.array(cc); dist = np.linalg.norm(d, axis=1); radial = d / np.maximum(dist, 1e-9)[:, None]
            ball = (np.abs(dist - rr * 0.97) < rr * 0.14) & ((radial * nm).sum(axis=1) > 0.6) & (radial @ gz > -0.35)
            # ...and anything eyeball-coloured (white, or the pupil) on and around it
            cols = vertex_colours(mesh)
            eyeish = (cols.min(axis=1) > 0.6) | (cols.max(axis=1) < 0.13)
            band = (np.abs(dist - rr) < rr * 0.35) & (radial @ gz > -0.45)
            ball |= eyeish & band
            # close small holes (a stray point left on the head would tear when the eye turns)
            ed = np.array([e_.vertices[:] for e_ in mesh.data.edges])
            for grow in (True, True, False, False):
                nb_sel = np.zeros(len(co)); nb_cnt = np.zeros(len(co))
                np.add.at(nb_sel, ed[:, 0], ball[ed[:, 1]]); np.add.at(nb_sel, ed[:, 1], ball[ed[:, 0]])
                np.add.at(nb_cnt, ed[:, 0], 1); np.add.at(nb_cnt, ed[:, 1], 1)
                frac = nb_sel / np.maximum(nb_cnt, 1)
                ball = (ball | ((frac > 0.0) & band)) if grow else (ball & (frac > 0.5))
            # if the eyeball is its own piece of the mesh (as googly eyes usually are), take the whole piece instead
            front = int(np.argmin(np.linalg.norm(co - (np.array(cc) + gz * rr), axis=1)))
            piece = island_of(mesh, front)
            if piece is not None and len(piece) < 4000 and np.max(np.linalg.norm(co[piece] - np.array(cc), axis=1)) < rr * 1.6:
                ball = np.zeros(len(co), bool); ball[piece] = True
                print(f"EYEBALL {who} {side}: its own piece of mesh")
            idx = [int(i) for i in np.nonzero(ball)[0]]
            for grp in mesh.vertex_groups:
                grp.remove(idx)
            mesh.vertex_groups.new(name=f"eye_{side}").add(idx, 1.0, 'REPLACE')
            print(f"EYEBALL {who} {side} {len(idx)} verts")

    out = []
    c = dict(c, eyes=eyes)
    A = math.radians(c.get("lid_reach", 108))     # how far round the eyeball a lid reaches from its middle
    # the head's surface, for putting the brows on the skin (not floating in front of it)
    deps = bpy.context.evaluated_depsgraph_get()

    def on_skin(p, g):
        """Where a line from in front of [p], back along the face direction [g], meets the head."""
        start = p + g * 0.3
        hit, loc, *_ = bpy.context.scene.ray_cast(deps, start, -g, distance=0.6)
        return (loc + g * 0.004) if hit else p
    for side, ctr, r, gaze, rest in c["eyes"]:
        g, h, u = frame(gaze)
        C = mathutils.Vector(ctr)
        curtain = c.get("lid_style", "shell") == "curtain"
        if curtain:
            # A curtain on the face: an oval patch of the face's own shape over the eye (rays straight back onto it),
            # a hair above the skin. It hangs from its bone at the top; the app squashes it up (open) or lets it
            # down (shut), so it never leaves the face.
            n_ = 12; ax, bz = r * 1.2, r * 1.05
            # how far back the skin is under each point of an oval grid (rays straight back from in front)
            depth, origin = {}, {}
            for i in range(-n_, n_ + 1):
                for j in range(-n_, n_ + 1):
                    a_, b_ = i / n_ * ax, j / n_ * bz - r * 0.05
                    if (a_ / ax) ** 2 + ((b_ + r * 0.05) / bz) ** 2 > 1.0:
                        continue
                    o = C + g * 0.5 + h * a_ + u * b_
                    origin[(i, j)] = o
                    hit, loc, nrm, *_ = bpy.context.scene.ray_cast(deps, o, -g, distance=1.0)
                    # only skin that faces the front, near the eye (rays skimming the side of the face land anywhere)
                    if hit and nrm.dot(g) > 0.35 and (loc - C).length < r * 1.7:
                        depth[(i, j)] = (o - loc).length
            raw = dict(depth)
            # fill the gaps from their neighbours, then smooth: a lid drapes over the folds, it doesn't follow each one
            nb = lambda k: [(k[0] + di, k[1] + dj) for di, dj in ((1, 0), (-1, 0), (0, 1), (0, -1))]
            for _ in range(40):
                missing = [k for k in origin if k not in depth]
                if not missing: break
                for k in missing:
                    ns = [depth[m] for m in nb(k) if m in depth]
                    if ns: depth[k] = sum(ns) / len(ns)
            for _ in range(4):
                depth = {k: (v + sum(depth.get(m, v) for m in nb(k)) / 4) / 2 for k, v in depth.items()}
            # always just in front of the skin underneath (never sunk into a bump), a little proud of it
            grid = {k: origin[k] - g * (min(depth[k], raw.get(k, depth[k])) - r * 0.07) for k in depth}
            verts, index = [], {}
            for key, v in grid.items():
                index[key] = len(verts); verts.append(v)
            faces = []
            for (i, j) in grid:
                q = [(i, j), (i + 1, j), (i + 1, j + 1), (i, j + 1)]
                if all(k in index for k in q):
                    faces.append(tuple(index[k] for k in q))
            # the lash line along the bottom edge: a tube through the lowest point of each column
            bottom = sorted(((i, min(j for (ii, j) in grid if ii == i)) for i in {k[0] for k in grid}))
            n0 = len(verts); tr = r * 0.06; tube = 6; lash_faces = []
            path = [grid[k] for k in bottom]
            for pi_, pnt in enumerate(path):
                t_ = (path[min(pi_ + 1, len(path) - 1)] - path[max(pi_ - 1, 0)]).normalized()
                a1 = g.cross(t_).normalized(); a2 = t_.cross(a1).normalized()
                for k in range(tube):
                    ang = 2 * math.pi * k / tube
                    verts.append(pnt + (a1 * math.cos(ang) + a2 * math.sin(ang)) * tr)
            for pi_ in range(len(path) - 1):
                for k in range(tube):
                    a0 = n0 + pi_ * tube; b0 = a0 + tube
                    lash_faces.append((a0 + k, a0 + (k + 1) % tube, b0 + (k + 1) % tube, b0 + k))
            me = bpy.data.meshes.new(f"lid_{side}")
            me.from_pydata([tuple(v) for v in verts], [], faces + lash_faces); me.update()
            me.materials.append(lid_mat); me.materials.append(lash_mat)
            for pi, poly in enumerate(me.polygons):
                poly.material_index = 1 if pi >= len(faces) else 0
                poly.use_smooth = True
            lid = bpy.data.objects.new(f"lidmesh_{side}", me); bpy.context.scene.collection.objects.link(lid)
            R = r; cdir = u
        else:
            R = r * 1.03                               # just outside the eyeball's furthest point: hugs it, never cut by it
            ec = math.radians(rest) + A                # the cap's middle: rest degrees above the gaze, plus its reach
            cdir = g * math.cos(ec) + u * math.sin(ec)
            # cap in its own frame: z = its middle, x = the eye's left-right axis
            zx = h; zz = cdir; zy = zz.cross(zx)
            rot = mathutils.Matrix((zx, zy, zz)).transposed()
            verts, faces = [], []
            rings, seg = 14, 28
            verts.append(C + rot @ mathutils.Vector((0, 0, R)))
            for i in range(1, rings + 1):
                th = A * i / rings
                for j in range(seg):
                    ph = 2 * math.pi * j / seg
                    verts.append(C + rot @ mathutils.Vector((R * math.sin(th) * math.cos(ph), R * math.sin(th) * math.sin(ph), R * math.cos(th))))
            for j in range(seg):
                faces.append((0, 1 + j, 1 + (j + 1) % seg))
            for i in range(rings - 1):
                a0, b0 = 1 + i * seg, 1 + (i + 1) * seg
                for j in range(seg):
                    faces.append((a0 + j, b0 + j, b0 + (j + 1) % seg, a0 + (j + 1) % seg))
            # the lash line: a little tube along the cap's edge
            n0 = len(verts); tr = r * 0.075; tube = 6
            for j in range(seg):
                ph = 2 * math.pi * j / seg
                edge = rot @ mathutils.Vector((R * math.sin(A) * math.cos(ph), R * math.sin(A) * math.sin(ph), R * math.cos(A)))
                radial = edge.normalized(); tang = rot @ mathutils.Vector((-math.sin(ph), math.cos(ph), 0))
                nrm = tang.cross(radial).normalized()
                for k in range(tube):
                    a = 2 * math.pi * k / tube
                    verts.append(C + edge + (radial * math.cos(a) + nrm * math.sin(a)) * tr)
            lash_faces = []
            # where the lid's edge comes furthest forward over the eye: the lashes are centred there
            front_ph = max((2 * math.pi * j / seg for j in range(seg)), key=lambda ph: (rot @ mathutils.Vector(
                (math.sin(A) * math.cos(ph), math.sin(A) * math.sin(ph), math.cos(A)))).dot(g))
            for j in range(seg):
                ph = 2 * math.pi * j / seg; ph2 = 2 * math.pi * (j + 1) / seg
                e1 = rot @ mathutils.Vector((math.sin(A) * math.cos(ph), math.sin(A) * math.sin(ph), math.cos(A)))
                e2 = rot @ mathutils.Vector((math.sin(A) * math.cos(ph2), math.sin(A) * math.sin(ph2), math.cos(A)))
                if abs(math.atan2(math.sin(ph - front_ph), math.cos(ph - front_ph))) > math.radians(55) or e1.dot(g) < 0:
                    continue                                           # lashes only along the middle of the lid's front edge
                for k in range(tube):
                    a = n0 + j * tube + k; b = n0 + j * tube + (k + 1) % tube
                    c2 = n0 + ((j + 1) % seg) * tube + (k + 1) % tube; d = n0 + ((j + 1) % seg) * tube + k
                    lash_faces.append((a, b, c2, d))
            me = bpy.data.meshes.new(f"lid_{side}")
            me.from_pydata([tuple(v) for v in verts], [], faces + lash_faces); me.update()
            skin = rim_texture(me, mesh, C, R, n0) if mesh is not None else None
            me.materials.append(skin or lid_mat); me.materials.append(lash_mat)
            for pi, poly in enumerate(me.polygons):
                poly.material_index = 1 if pi >= len(faces) else 0
                poly.use_smooth = True
            lid = bpy.data.objects.new(f"lidmesh_{side}", me); bpy.context.scene.collection.objects.link(lid)   # (the app turns its bone, lid_{side})
        # the brow: an arched, tapered tube above the eye, thicker at the inner end
        inner = -1.0 if (side == "L") == (h.x > 0) else 1.0          # which end of h is nearer the nose
        bh = c.get("brow_height", 1.3)
        mid = on_skin(C + u * (r * bh), g)                           # how far forward the skin is there
        depth = (mid - C).dot(g)
        pts, n = [], 14
        for i in range(n + 1):
            s_ = -1 + 2 * i / n
            # a gentle arch across the brow (not hugging the eye), its ends curving back into the face a little
            thick = r * (0.17 if s_ * inner > 0 else 0.1) * (1 - 0.45 * abs(s_)) + r * 0.035
            p_ = C + h * (s_ * r * 1.05) + u * (r * bh + r * 0.16 * (1 - s_ * s_)) + g * (depth - r * 0.25 * s_ * s_ + thick * 0.5)
            pts.append((p_, thick))
        bc = C + u * (r * bh)
        bverts, bfaces, ring = [], [], 8
        for i, (p, thick) in enumerate(pts):
            t = (pts[min(i + 1, n)][0] - pts[max(i - 1, 0)][0]).normalized()
            a1 = g.cross(t).normalized(); a2 = t.cross(a1).normalized()
            for k in range(ring):
                ang = 2 * math.pi * k / ring
                bverts.append(p + (a1 * math.cos(ang) * 0.6 + a2 * math.sin(ang)) * thick)
        for i in range(n):
            for k in range(ring):
                a = i * ring + k; b = i * ring + (k + 1) % ring
                bfaces.append((a, b, b + ring, a + ring))
        bfaces.append(tuple(range(ring))[::-1]); bfaces.append(tuple(n * ring + k for k in range(ring)))
        bm = bpy.data.meshes.new(f"brow_{side}")
        bm.from_pydata([tuple(v) for v in bverts], [], bfaces); bm.update()
        bm.materials.append(brow_mat)
        for poly in bm.polygons: poly.use_smooth = True
        brow = bpy.data.objects.new(f"browmesh_{side}", bm); bpy.context.scene.collection.objects.link(brow)
        for obj, bone in ((lid, f"lid_{side}"), (brow, f"brow_{side}")):
            mw = obj.matrix_world.copy()
            obj.parent = arm; obj.parent_type = 'BONE'; obj.parent_bone = bone
            obj.matrix_world = mw
            out.append(obj)
        # what the app needs: which way the lid bone turns to close, and how far
        bpy.context.view_layer.update()
        pb = arm.pose.bones[f"lid_{side}"]
        pb.rotation_mode = 'XYZ'
        def front_cover(deg):
            pb.rotation_euler = (0, math.radians(deg), 0); bpy.context.view_layer.update()
            w = arm.matrix_world @ pb.matrix @ arm.data.bones[f"lid_{side}"].matrix_local.inverted() @ (C + cdir * R)
            mid = (w - C).normalized()
            return math.degrees(math.atan2(mid.dot(u), mid.dot(g)))   # the cap's middle, degrees round from the gaze
        up0, up10 = (0, -1) if curtain else (front_cover(0), front_cover(10))
        sign = 1 if (up10 - up0 + 540) % 360 - 180 < 0 else -1  # +sign brings it round towards the front (closing)
        pb.rotation_euler = (0, 0, 0)
        pbb = arm.pose.bones[f"brow_{side}"]; pbb.rotation_mode = 'XYZ'
        def inner_z(deg):
            pbb.rotation_euler = (0, math.radians(deg), 0); bpy.context.view_layer.update()
            m = arm.matrix_world @ pbb.matrix @ arm.data.bones[f"brow_{side}"].matrix_local.inverted()
            return (m @ (bc + h * (inner * r * 1.05))).z
        tilt = 1 if inner_z(10) < inner_z(0) else -1           # +tilt lowers the inner end (cross)
        pbb.rotation_euler = (0, 0, 0)
        bpy.context.view_layer.update()
        # shut: the cap's middle comes round to just above the line of sight (so its edge is well below the eye)
        if curtain:
            print(f"FACE {who} {side} lid curtain (the app scales it from nothing, open, to 1, shut) brow_cross_sign {tilt} r {r}")
        else:
            print(f"FACE {who} {side} lid_close_sign {sign} closed_deg {round(rest + math.degrees(A) - 5)} brow_cross_sign {tilt} r {r}")
    bpy.ops.object.select_all(action='DESELECT')
    return out


def build(src, out, who):
    c = CHARACTERS[who]
    bpy.ops.wm.read_factory_settings(use_empty=True)
    bpy.ops.import_scene.gltf(filepath=src)
    mesh = [o for o in bpy.context.scene.objects if o.type == 'MESH'][0]
    bpy.context.view_layer.objects.active = mesh
    bpy.ops.object.transform_apply(location=True, rotation=True, scale=True)
    if c.get("remove"):                                    # bits of the sculpt that don't belong (see each character)
        import bmesh
        co0 = np.array([v.co[:] for v in mesh.data.vertices])
        gone = c["remove"](co0, vertex_colours(mesh))
        bm = bmesh.new(); bm.from_mesh(mesh.data); bm.verts.ensure_lookup_table()
        bmesh.ops.delete(bm, geom=[bm.verts[int(i)] for i in np.nonzero(gone)[0]], context='VERTS')
        bm.to_mesh(mesh.data); bm.free(); mesh.data.update()
        print("REMOVED", who, int(gone.sum()), "verts")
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
    HOOF = 0.13 * (c["belly"] - c["floor"])          # ankle (fetlock) to the sole: the hoof bone
    ankle_z0 = c["floor"] + 0.02 + HOOF
    knee_z = ankle_z0 + (c["belly"] + 0.04 - ankle_z0) * 0.45   # thigh and shin about even (both bones can fold right up)
    for leg, foot in feet.items():
        parent = "chest" if leg[0] == "F" else "hips"
        top = (foot[0], foot[1], c["belly"] + 0.04)
        knee = (foot[0], foot[1] - 0.02, knee_z)
        ankle = (foot[0], foot[1], c["floor"] + 0.02 + HOOF)
        bone(f"{leg}_upper", top, knee, parent)
        bone(f"{leg}_lower", knee, ankle, f"{leg}_upper", True)
        # the hoof: its own bone, so the sole can sit flat on the ground whatever angle the leg is at
        bone(f"{leg}_hoof", ankle, (foot[0], foot[1], c["floor"] + 0.02), f"{leg}_lower", True)
    # jiggle parts: a bone from where the part hangs (its pin) towards its middle
    colours = vertex_colours(mesh)
    jiggle = []
    for name, parent, select, pin in c.get("jiggle", []):
        # hanging things are picked out exactly (colour, inside their own box); the rest keep their main pieces
        sel = select(verts, colours) if pin == "highest" else main_pieces(mesh, select(verts, colours))
        if sel.sum() < 10:
            print("JIGGLE skipped (not found)", name); continue
        pts = verts[sel]; mid = pts.mean(axis=0)
        if pin == "highest":                            # where its string or strap is tied on
            pivot = pts[np.argmax(pts[:, 2])].copy()
        elif pin == "top":
            pivot = np.array([mid[0], mid[1], pts[:, 2].max()])
        else:                                           # "back": the end nearest the body (largest Y)
            pivot = np.array([mid[0], pts[:, 1].max(), pts[:, 2].max()])
        tip = mid if np.linalg.norm(mid - pivot) > 0.03 else pivot + np.array([0, 0, -0.08])
        reach = max(0.02, float(np.percentile(np.linalg.norm(pts - pivot, axis=1), 90)))
        if name == "tongue":
            # A floppy tongue: a chain of 3 bones down its middle (following its curve), each swinging on its own.
            d = np.linalg.norm(pts - pivot, axis=1)
            far = float(np.percentile(d, 97))
            nodes = [pivot]
            for k in (1, 2, 3):
                band = (d > far * (k - 0.5) / 3) & (d <= far * (k + 0.5) / 3) if k < 3 else d > far * 2.5 / 3
                nodes.append(pts[band].mean(axis=0) if band.sum() > 3 else pivot + (tip - pivot) * k / 1.5)
            chain = ["tongue", "tongue_2", "tongue_3"]
            for k, bn in enumerate(chain):
                bone(bn, nodes[k], nodes[k + 1], parent if k == 0 else chain[k - 1], k > 0)
            jiggle.append((name, sel, pivot, reach, (np.linalg.norm(verts - pivot, axis=1) / max(far, 1e-3)).clip(0, 1)))
            print("JIGGLE tongue chain", int(sel.sum()), "verts", [np.round(nn, 2).tolist() for nn in nodes])
            continue
        bone(name, pivot, tip, parent)
        jiggle.append((name, sel, pivot, reach, None))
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
    names = body + [f"{l}_{p}" for l in feet for p in ("upper", "lower", "hoof")]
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
    # the hoof itself is solid (below the fetlock it follows the hoof bone only), so it never squashes or bends
    ankle_z = c["floor"] + 0.02 + HOOF
    for li, l in enumerate(leg_list):
        solid = (leg_of == li) & (verts[:, 2] < ankle_z - 0.3 * HOOF)
        W[solid] = 0.0
        W[solid, names.index(f"{l}_hoof")] = 1.0
    # strapped-on things: solid with one body bone (their main pieces only, so wool of the same colour stays put)
    for bone_name, select in c.get("solid", []):
        sel = main_pieces(mesh, select(verts, vertex_colours(mesh)))
        W[sel] = 0.0
        W[sel, names.index(bone_name)] = 1.0
        print("SOLID", bone_name, int(sel.sum()), "verts")
    if c.get("head_rigid"):
        rigid = c["head_rigid"](verts) & (leg_of < 0)
        W[rigid] = 0.0
        W[rigid, names.index("head")] = 1.0
    # the lower jaw: its vertices follow the jaw, fading in from the hinge
    jaw_pivot = np.array(c["jaw"][0])
    names.append("jaw")
    kj = np.clip((jaw_pivot[1] - verts[:, 1]) / 0.06, 0.0, 1.0) * c["jaw"][2](verts)
    if c.get("jaw_soft"):
        lo, hi = c["jaw_soft"]
        kj = kj * np.clip((hi - verts[:, 2]) / (hi - lo), 0.0, 1.0)
    # Soften the jaw's edge along the mesh itself: where the jaw meets the cheeks and lips the skin stretches
    # gently, like lips, instead of tearing into flaps and spikes. (Teeth are separate pieces of mesh, so the
    # upper teeth never pick any of it up.)
    ed = np.array([e.vertices[:] for e in mesh.data.edges])
    _, weld = np.unique(np.round(verts, 5), axis=0, return_inverse=True)
    weld = weld.ravel()
    for _ in range(4):
        tot = np.zeros(n); cnt = np.zeros(n)
        np.add.at(tot, ed[:, 0], kj[ed[:, 1]]); np.add.at(cnt, ed[:, 0], 1)
        np.add.at(tot, ed[:, 1], kj[ed[:, 0]]); np.add.at(cnt, ed[:, 1], 1)
        avg = np.where(cnt > 0, tot / np.maximum(cnt, 1), kj)
        near = verts[:, 1] < jaw_pivot[1] + 0.03                    # only around the mouth, not the whole head
        kj = np.where(near, 0.5 * kj + 0.5 * avg, kj)
        # the mesh is split along its texture seams (one point, several vertices): they must share one weight,
        # or the seam opens into a crack
        kj = np.bincount(weld, weights=kj) [weld] / np.bincount(weld)[weld]
    W = np.hstack([W * (1 - kj)[:, None], kj[:, None]])
    # jiggle parts: their vertices follow the jiggle bone, fading in from the pin so nothing tears
    # (A part belongs only to itself and what it hangs from: the bell to the head, the mug to the tail...
    # never to the body around it, or it stretches when the head moves.)
    parent_of = {name: parent for name, parent, _, _ in c.get("jiggle", [])}
    rigid_parts = {"mug", "bell"}                 # solid objects: they swing whole, never stretch
    polys = None
    for jn, sel, pivot, reach, along in jiggle:
        if along is not None:                      # the tongue chain: blend down the chain by distance from the root
            u = along * 3.0                        # 0 at the root (jaw), 1, 2, 3 at the ends of each bone
            owners = [parent_of[jn], "tongue", "tongue_2", "tongue_3"]
            for bn in owners[1:]:
                names.append(bn); W = np.hstack([W, np.zeros((n, 1))])
            W[sel] = 0.0
            us = u[sel]
            lo = np.clip(np.floor(us).astype(int), 0, 2); fr = np.clip(us - lo, 0, 1)
            rows = np.nonzero(sel)[0]
            for node in range(3):
                m = lo == node
                W[rows[m], names.index(owners[node])] = 1 - fr[m]
                W[rows[m], names.index(owners[node + 1])] = fr[m]
            continue
        names.append(jn)
        if jn in rigid_parts:
            # Solid things swing whole. The mesh has long triangles bridging the part to what's around it: pull
            # their outside corners in (a few rings), so a swing never tears out spikes. Only the top of the
            # string or strap blends into what it hangs from.
            if polys is None: polys = [tuple(p.vertices) for p in mesh.data.polygons]
            far = np.linalg.norm(verts - pivot, axis=1) > 0.08
            for _ in range(4):
                add = set()
                for pv in polys:
                    a = sel[list(pv)]
                    if a.any() and not a.all(): add.update(i for i in pv if not sel[i] and far[i])
                if not add: break
                sel = sel.copy(); sel[list(add)] = True
            k = np.clip(np.linalg.norm(verts - pivot, axis=1) / 0.08, 0.0, 1.0)
        else:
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
    gloves = make_gloves(arm, leg_len)          # boxing gloves on the front hooves (the app shows them in a fight)
    face = make_face(arm, who, mesh)            # eyelids and eyebrows (the app blinks and emotes with them)
    for o in [mesh, arm] + gloves + face:
        o.select_set(True)
    if TEXTURE:                                 # the full-detail texture from the original model (same UV layout)
        full = bpy.data.images.load(TEXTURE)
        for m in mesh.data.materials:
            for nd in (m.node_tree.nodes if m and m.use_nodes else []):
                if nd.type == 'TEX_IMAGE' and nd.image is not None and nd.image != full:
                    print("TEXTURE", nd.image.size[:], "->", full.size[:])
                    nd.image = full
    bpy.ops.export_scene.gltf(filepath=out, export_format='GLB', use_selection=True,
                              export_animation_mode='ACTIONS', export_image_format='JPEG', export_jpeg_quality=92)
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

    # ---- feet that really plant: forward kinematics in Python (no scene update needed), and a
    # two-bone IK per leg, so a hoof on the ground stays put while the body passes over it.
    from mathutils import Matrix, Vector
    rest = {b.name: b.bone.matrix_local.copy() for b in pb}
    rest_inv = {n: m.inverted() for n, m in rest.items()}
    mw = arm.matrix_world.copy()

    def pose_mat(name, cache):
        m = cache.get(name)
        if m is not None: return m
        b = pb[name]
        basis = Matrix.Translation(b.location) @ b.rotation_euler.to_matrix().to_4x4()
        if b.parent: m = pose_mat(b.parent.name, cache) @ rest_inv[b.parent.name] @ rest[name] @ basis
        else: m = rest[name] @ basis
        cache[name] = m
        return m

    def fk_tail(name):
        return mw @ (pose_mat(name, {}) @ Vector((0, pb[name].bone.length, 0)))

    # FK must agree with Blender's own pose evaluation
    reset(); pb["chest"].rotation_euler.x = 0.3; pb["FL_upper"].rotation_euler.x = 0.4; pb["FL_lower"].rotation_euler.x = -0.5
    pb["root"].location.z = 0.05; settle()
    assert (fk_tail("FL_lower") - world_tail("FL_lower")).length < 1e-4, (fk_tail("FL_lower"), world_tail("FL_lower"))
    reset(); settle()
    rest_foot = {l: world_tail(f"{l}_hoof").copy() for l in legs}          # where each sole meets the ground
    HK = {l: pb[f"{l}_hoof"].bone.length for l in legs}                    # ankle above the sole (hoof upright)
    from mathutils import Quaternion
    HOOF_REST = {l: (pb[f"{l}_lower"].bone.matrix_local.inverted() @ pb[f"{l}_hoof"].bone.matrix_local) for l in legs}

    def flatten_hooves():
        """Soles flat on the ground: a hoof near the floor turns back to how it stands at rest (upright, the
        whole sole down, never rocked back onto its heel), whatever angle the leg above it is at. Lifted, it
        hangs from the leg as it is (easing between, so a step peels off the ground and sets back down)."""
        settle()
        for l in legs:
            lo, ho = pb[f"{l}_lower"], pb[f"{l}_hoof"]
            ankle_z = world_tail(f"{l}_lower").z
            k = max(0.0, min(1.0, 1.0 - (ankle_z - (floor + 0.02 + HK[l])) / (0.7 * HK[l])))
            parent = (lo.matrix @ HOOF_REST[l]).to_quaternion()
            flat = parent.inverted() @ ho.bone.matrix_local.to_quaternion()
            ho.rotation_euler = Quaternion().slerp(flat, k * k * (3 - 2 * k)).to_euler('XYZ')
        settle()
    # Knees: front ones fold forward-pointing (the hoof tucks back), hind hocks point backward.
    IK_MISSES = [0]

    def plane_angle(v):
        return math.atan2(v.z, v.y)

    def wrap(x):
        while x > math.pi: x -= 2 * math.pi
        while x < -math.pi: x += 2 * math.pi
        return x

    def bone_ends(name):
        m = mw @ pose_mat(name, {})
        return m @ Vector((0, 0, 0)), m @ Vector((0, pb[name].bone.length, 0))

    # which way a +X turn of each leg bone swings it, in the side (y-z) plane
    turn_sign = {}
    for l in legs:
        for part in ("upper", "lower"):
            nm_ = f"{l}_{part}"
            reset(); h0, t0 = bone_ends(nm_); a0 = plane_angle(t0 - h0)
            pb[nm_].rotation_euler.x = 0.1; h1, t1 = bone_ends(nm_); a1 = plane_angle(t1 - h1)
            turn_sign[nm_] = 1.0 if wrap(a1 - a0) > 0 else -1.0
    reset()

    IK_WORST = [0.0]
    CONTACT = {}
    PLANTED = {}                                  # hooves the current move has put somewhere (this frame)

    def plant(leg, ty, tz):
        """Put the hoof on (y, z): solve exactly in the leg's plane, then nudge the aim by whatever is left over
        (the body's sway tilts the leg's plane a little) until the hoof lands where it should."""
        PLANTED[leg] = (ty, tz)
        tz += HK[leg]                                        # the leg reaches for the ankle; the hoof stands under it
        aim_y, aim_z = ty, tz
        for _ in range(4):
            plant_once(leg, aim_y, aim_z)
            f = fk_tail(f"{leg}_lower")
            ey, ez = ty - f.y, tz - f.z
            if abs(ey) + abs(ez) < 2e-4: break
            aim_y += ey; aim_z += ez
        f = fk_tail(f"{leg}_lower")
        IK_WORST[0] = max(IK_WORST[0], abs(ty - f.y) + abs(tz - f.z))

    def plant_once(leg, ty, tz):
        """Two-bone IK, solved exactly in the side plane: the hoof goes to (y, z), the knee (front) points
        forward and the hock (hind) points back, as on the real animal."""
        up, lo = f"{leg}_upper", f"{leg}_lower"
        L1, L2 = pb[up].bone.length, pb[lo].bone.length
        want_fwd = leg[0] == "F"
        for _ in range(2):                                   # a second pass mops up any twist from the body's pose
            hip, _k = bone_ends(up)
            dy, dz = ty - hip.y, tz - hip.z
            d = math.hypot(dy, dz)
            if d > (L1 + L2) * 0.999: IK_MISSES[0] += _ == 1
            d = min(max(d, abs(L1 - L2) + 1e-4), (L1 + L2) * 0.999)
            phi = math.atan2(dz, dy)
            alpha = math.acos(max(-1.0, min(1.0, (L1 * L1 + d * d - L2 * L2) / (2 * L1 * d))))
            best = None
            for sgn in (1, -1):
                th = phi + sgn * alpha
                ky, kz = L1 * math.cos(th), L1 * math.sin(th)
                fwd = ky * dz - kz * dy                      # > 0: the joint sits forward of the hip-hoof line
                if (fwd > 0) == want_fwd: best = th
            th = best if best is not None else phi
            # turn the upper bone to that angle, then the lower one to point at the target
            hu, tu = bone_ends(up)
            pb[up].rotation_euler.x += turn_sign[up] * wrap(th - plane_angle(tu - hu))
            hl, tl = bone_ends(lo)
            pb[lo].rotation_euler.x += turn_sign[lo] * wrap(math.atan2(tz - hl.z, ty - hl.y) - plane_angle(tl - hl))

    def foot_path(leg, p, stride, height, duty):
        """Where the hoof is at phase p: planted and gliding back at an even speed for [duty], then
        lifted and swung forward (forward is -y), easing in and out."""
        r = rest_foot[leg]
        p %= 1.0
        if p < duty:
            return r.y - stride / 2 + stride * p / duty, r.z, True
        q = (p - duty) / (1 - duty)
        ease = (1 - math.cos(math.pi * q)) / 2
        return r.y + stride / 2 - stride * ease, r.z + height * S(math.pi * q) * (1.0 if q < 0.5 else 0.85), False

    def gait(t, phases, stride, height, duty, which=None, sway=0.0):
        """All four legs (or [which]) stepping. Call after the body is posed. [sway]: how far the body
        shifts its weight over the legs on the ground (its centre of gravity follows its support)."""
        if sway:
            ws = xs = 0.0
            for leg, ph in zip(legs, phases):
                p = (t + ph) % 1.0
                if p < duty:
                    w = S(math.pi * p / duty) + 0.25
                    ws += w; xs += w * rest_foot[leg].x
            if ws: pb["root"].location.x -= sway * xs / ws          # the root's local X is the world's -X
        for leg, ph in zip(legs, phases):
            if which and leg not in which: continue
            y, z, _ = foot_path(leg, t + ph, stride, height, duty)
            plant(leg, y, z)

    def ground_speed(stride, duty, frames):
        return stride / (duty * frames / FPS)

    # The gaits. Goats walk a 4-beat walk (hind, fore, hind, fore); llamas pace (both legs on a side together).
    WALK_PH = [0.0, 0.5, 0.05, 0.55] if fast else [0.25, 0.75, 0.0, 0.5]
    RUN_PH = [0.5, 0.6, 0.0, 0.1]                # a rotary gallop: hinds push, then fronts reach
    W_STRIDE, W_HEIGHT, W_DUTY, W_FRAMES = 0.8 * leg_len, 0.2 * leg_len, (0.6 if fast else 0.66), 32
    R_STRIDE, R_HEIGHT, R_DUTY, R_FRAMES = (1.1 if fast else 1.0) * leg_len, 0.38 * leg_len, 0.38, (16 if fast else 20)
    def crouch_for(stride):
        """How far the body must sink so a leg can reach half a stride forward and back without going straight."""
        L = leg_len + 0.04 - HK["FL"]                # hip to ankle (the hoof stands upright below)
        return L - math.sqrt(max(1e-6, L * L - (stride / 2) ** 2)) + 0.04 * leg_len
    CROUCH = crouch_for(W_STRIDE)
    R_CROUCH = crouch_for(R_STRIDE) + 0.06 * leg_len    # the back flexes in a gallop: a little more room

    grounded = set()

    def action(name, frames, fn, ground=False):
        act = bpy.data.actions.new(name); act.use_fake_user = True
        arm.animation_data_create(); arm.animation_data.action = act
        m0 = IK_MISSES[0]; IK_WORST[0] = 0.0
        feet_z = {l: [] for l in legs}; feet_y = {l: [] for l in legs}
        for f in range(frames + 1):
            t = f / frames                      # 0..1 across the loop
            reset(); PLANTED.clear()
            fn(t)
            placed = dict(PLANTED)
            if ground:
                # Any leg the move doesn't use stays planted where it stands: the body leans and sways over
                # its feet (its weight goes where it should) instead of the feet sliding about.
                free = [l for l in legs if pb[f"{l}_upper"].rotation_euler.x == 0 and pb[f"{l}_lower"].rotation_euler.x == 0]
                # If the move lifts the body (breathing, turning the head, a yawn), a straight leg can't reach the
                # ground any more and the hoof would float: sink the body just enough that every planted leg reaches.
                need = 0.0
                for l in free:
                    hip = bone_ends(f"{l}_upper")[0]
                    reach = (pb[f"{l}_upper"].bone.length + pb[f"{l}_lower"].bone.length) * 0.97
                    dy, dz = rest_foot[l].y - hip.y, rest_foot[l].z + HK[l] - hip.z
                    if dy * dy + dz * dz > reach * reach and reach > abs(dy):
                        need = max(need, -dz - math.sqrt(reach * reach - dy * dy))
                if need > 0:
                    lift(-need)
                    for l, (py_, pz_) in placed.items(): plant(l, py_, pz_)    # the move's own footing, put back
                for l in free:
                    plant(l, rest_foot[l].y, rest_foot[l].z)
            flatten_hooves()
            if ground:
                # keep the lowest sole exactly on the floor: real ground contact
                lowest = min(world_tail(f"{l}_hoof").z for l in legs)
                lift(floor + 0.02 - lowest)
                settle()
                for l in legs:
                    w = world_tail(f"{l}_hoof"); feet_z[l].append(w.z); feet_y[l].append(w.y)
            for b in pb:
                b.keyframe_insert("rotation_euler", frame=f + 1)
                b.keyframe_insert("location", frame=f + 1)
        arm.animation_data.action = None
        if ground and feet_z["FL"]:
            fl = floor + 0.02
            on = {l: sum(1 for z in feet_z[l] if z - fl < 0.004) / len(feet_z[l]) for l in legs}
            # a planted hoof should glide back evenly (gaits) or stay put: how unevenly does it move while down?
            skate = 0.0
            for l in legs:
                d = [feet_y[l][i + 1] - feet_y[l][i] for i in range(len(feet_y[l]) - 1)
                     if feet_z[l][i] - fl < 0.004 and feet_z[l][i + 1] - fl < 0.004]
                if len(d) > 2: skate = max(skate, max(d) - min(d))
            CONTACT[name] = (on, skate)
        if IK_MISSES[0] > m0 or IK_WORST[0] > 0.005:
            print("IK in", name, "out of reach", IK_MISSES[0] - m0, "of", (frames + 1) * 4, "worst hoof error", round(IK_WORST[0], 4))
        if ground: grounded.add(name)

    # idle: breathing, looking about (left, right, up), a little chew now and then
    def idle(t):
        rx("chest", 2 * S(TAU * t)); rz("neck", 22 * S(TAU * t)); rx("neck", -6 * S(TAU * 2 * t + 1))
        rz("head", 10 * S(TAU * t + 0.5)); ry("head", 6 * S(TAU * t))
        # chewing the cud: the jaw goes round and round (open, across, shut), with a pause to look about
        chew = 1.0 if (t < 0.45 or t > 0.7) else 0.0
        jaw(2 + chew * (5 + 5 * S(TAU * 6 * t))); rz("jaw", chew * 6 * S(TAU * 6 * t + 1.2))
        rz("tail", 14 * S(TAU * 2 * t)); rx("tail", 6 * S(TAU * t))
    action("idle", 90, idle, ground=True)

    # walk: real footfalls; the body rises over each planted leg, sways side to side, the head nods with the steps
    def walk(t):
        lift(-CROUCH - 0.02 * leg_len * (1 + S(TAU * 2 * t + 1.2)) / 2)     # dips a little as each foot lands
        rz("chest", 3 * S(TAU * t)); rz("hips", -3 * S(TAU * t)); ry("chest", 2 * S(TAU * t))
        rx("neck", 7 * S(TAU * 2 * t)); rx("head", -4 * S(TAU * 2 * t + 0.6)); rz("neck", 5 * S(TAU * t))
        jaw(5 + 5 * S(TAU * 2 * t + 0.4)); rz("jaw", 3 * S(TAU * t)); rz("tail", 14 * S(TAU * t)); rx("chest", 2 * S(TAU * 2 * t))
        gait(t, WALK_PH, W_STRIDE, W_HEIGHT, W_DUTY, sway=0.45)
    action("walk", W_FRAMES, walk, ground=True)

    # run (zoomies): a gallop, the back flexing, neck stretched out, mouth open
    def run(t):
        lift(-R_CROUCH - 0.05 * leg_len * (1 + S(TAU * t + 0.5)) / 2)
        rx("chest", CHEST * 5 * S(TAU * t)); rx("hips", HIP * 5 * S(TAU * t + math.pi))
        rx("neck", -12 + 9 * S(TAU * t + 0.8)); rx("head", 6 * S(TAU * t + 1.6))
        jaw(14 + 8 * S(TAU * t)); rx("tail", 25); rz("tail", 10 * S(TAU * t))
        gait(t, RUN_PH, R_STRIDE, R_HEIGHT, R_DUTY, sway=0.15)
    action("run", R_FRAMES, run, ground=True)

    # hop: crouch, spring, tuck, land (one-shot); mouth open in the air
    def hop(t):
        crouch = max(0.0, 1 - abs(t - 0.1) / 0.1) + max(0.0, 1 - abs(t - 0.9) / 0.1)
        air = max(0.0, S(math.pi * min(1.0, max(0.0, (t - 0.2) / 0.6))))
        for leg in legs:
            rx(f"{leg}_upper", LEG * (25 if leg[0] == "F" else -25) * air - LEG * 8 * crouch)
            rx(f"{leg}_lower", -LEG * (45 if leg[0] == "F" else -45) * air + LEG * 20 * crouch)
        lift(-0.05 * crouch * leg_len); rx("neck", -10 * air); jaw(18 * air); rx("tail", 25 * air)
    action("hop", 24, hop)

    # crouch: winding up for a jump (and soaking up a landing): body down on bent legs, head low, tail up
    def crouch(t):
        lift(-0.2 * leg_len)
        rx("chest", CHEST * 6); rx("hips", -HIP * 4); rx("neck", NECK * 10); jaw(4)
        rx("tail", TAIL * 20)
    action("crouch", 10, crouch, ground=True)

    # air: one whole jump, scrubbed by where they are in it (0 take-off, 0.5 the top, 1 landing), not by time:
    # hind legs pushing off behind, everything tucked at the top, front legs reaching down to land;
    # nose up going up, level at the top, nose down coming down
    def air(t):
        push = max(0.0, 1 - t / 0.3); tuck = S(math.pi * t); reach = max(0.0, (t - 0.6) / 0.4)
        for leg in ("FL", "FR"):
            rx(f"{leg}_upper", LEG * (10 * push + 30 * tuck + 30 * reach))
            rx(f"{leg}_lower", -LEG * (10 * push + 85 * tuck * (1 - reach) + 10 * reach))
        for leg in ("BL", "BR"):
            rx(f"{leg}_upper", -LEG * (45 * push) + LEG * (25 * tuck * (1 - push)))
            rx(f"{leg}_lower", LEG * (10 * push + 75 * tuck))
        rx("chest", -CHEST * 10 * push + CHEST * 10 * reach)
        rx("hips", HIP * 8 * push - HIP * 6 * reach)
        rx("neck", -NECK * 14 * push + NECK * 10 * reach); jaw(8 + 14 * tuck)
        rx("tail", TAIL * (20 + 25 * tuck)); rz("tail", 15 * S(TAU * 2 * t))
    action("air", 30, air)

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
    def front_on_ground(reach=0.93):
        """Sitting up, the chest rides on straight-ish front legs: lower (or raise) the body so they reach the floor."""
        shoulder = mw @ (pose_mat("FL_upper", {}) @ Vector((0, 0, 0)))
        L = pb["FL_upper"].bone.length + pb["FL_lower"].bone.length
        lift(rest_foot["FL"].z + HK["FL"] + reach * L - shoulder.z)       # the ankle, with the hoof upright below it
        butt = mw @ (pose_mat("tail", {}) @ Vector((0, 0, 0)))
        return butt.z - rest_foot["BL"].z                  # how high the rump sits

    SIT_TILT = {}
    def sit_tilt(chest, reach):
        """How far to tip the hips so that, sitting up on the front legs, the rump just touches the ground."""
        key = (chest, reach)
        if key not in SIT_TILT:
            best = 28
            for deg in range(20, 41, 3):                      # no more than 40: past that it's a rear, not a sit
                reset(); rx("hips", HIP * deg); rx("chest", -CHEST * chest)
                best = deg
                if front_on_ground(reach) < 0.07 * leg_len: break
            reset(); SIT_TILT[key] = best
            print("SIT tilt", key, best)
        return SIT_TILT[key]

    def sit_hind():
        """Sat down properly: the hocks rest on the ground behind, the hind hooves tucked forward under the belly."""
        for leg in ("BL", "BR"):
            plant(leg, rest_foot[leg].y - 0.35 * leg_len, rest_foot[leg].z)

    def sit(t):
        tilt = sit_tilt(8, 0.93)
        rx("hips", HIP * tilt); rx("chest", -CHEST * 8); rx("neck", NECK * 0.8 * (tilt - 20))   # head back over the feet
        front_on_ground()
        rx("neck", -NECK * 10 + 3 * S(TAU * t)); rz("head", 8 * S(TAU * t)); rz("tail", 10 * S(TAU * t)); jaw(2 + 3 * max(0.0, S(TAU * 4 * t)))
        rx("chest", 1.5 * S(TAU * 2 * t))
        sit_hind()
        for leg in ("FL", "FR"):                       # front legs straight down, hooves where they were
            plant(leg, rest_foot[leg].y - 0.05 * leg_len, rest_foot[leg].z)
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
        pb["root"].location.y -= 0.18 * leg_len * k        # weight back over the hind legs (root local Y = world -Y)
        lift(-0.12 * leg_len * k)                         # hind legs crouch to take it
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
        rx("neck", -NECK * 12); rz("head", 12 * S(TAU * t)); jaw(10 + 6 * S(TAU * 2 * t))
        rz("tail", 40 * S(TAU * 3 * t)); rx("tail", TAIL * 25)
        for leg in ("FL", "FR"):                          # elbows down, front hooves reaching forward on the ground
            plant(leg, rest_foot[leg].y - 0.3 * leg_len, rest_foot[leg].z)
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
        lift(-R_CROUCH - 0.04 * leg_len - 0.04 * leg_len * (1 + S(TAU * t + 0.5)) / 2)
        rx("neck", NECK * 32); rx("head", NECK * 14); rx("chest", CHEST * 6); jaw(6); rx("tail", TAIL * 20)
        gait(t, RUN_PH, R_STRIDE, R_HEIGHT, R_DUTY)
    action("headbutt", R_FRAMES, headbutt, ground=True)

    # wave: "hi!" with a front hoof
    def wave(t):
        rx("FL_upper", LEG * 75); rx("FL_lower", -LEG * 30); rz("FL_upper", 22 * S(TAU * 2 * t))
        rx("hips", HIP * 6); rz("neck", -SIDE * 10); rz("head", 10 * S(TAU * t)); jaw(10 + 6 * S(TAU * 2 * t))
        rz("tail", 25 * S(TAU * 2 * t))
    action("wave", 30, wave, ground=True)

    # tailchase: curled round after its own tail (the app spins them round meanwhile)
    def tailchase(t):
        lift(-CROUCH)
        rz("neck", SIDE * 40); rz("chest", SIDE * 14); rz("hips", -SIDE * 14); rz("tail", SIDE * 45)
        rx("neck", NECK * 10); jaw(12 + 8 * S(TAU * 2 * t))
        gait(t, WALK_PH, W_STRIDE * 0.5, W_HEIGHT, W_DUTY)
    action("tailchase", 16, tailchase, ground=True)

    # yawn: neck stretched up, mouth wide
    def yawn(t):
        k = S(math.pi * t)
        rx("neck", -NECK * 18 * k); rx("head", -NECK * 12 * k); jaw(34 * k); rx("chest", -CHEST * 4 * k)
    action("yawn", 40, yawn, ground=True)

    # sniff: nose to the ground, twitching
    def sniff(t):
        lift(-CROUCH)
        rx("neck", NECK * 32); rx("head", NECK * (12 + 4 * S(TAU * 4 * t))); jaw(2); rz("head", 8 * S(TAU * t))
        rz("tail", 10 * S(TAU * 2 * t))
        gait(t, WALK_PH, W_STRIDE * 0.3, W_HEIGHT * 0.6, W_DUTY)
    action("sniff", 32, sniff, ground=True)

    # dance: bouncing to the beat, head bopping, stepping side to side
    def dance(t):
        b = abs(S(TAU * t))
        lift(-CROUCH - 0.04 * leg_len * b)                # bouncing down on the beat
        rx("neck", NECK * 10 * S(TAU * 2 * t)); rz("head", 12 * S(TAU * t)); jaw(10 * b)
        rz("tail", 30 * S(TAU * 2 * t)); ry("chest", 8 * S(TAU * t)); rz("chest", 5 * S(TAU * t)); rz("hips", -5 * S(TAU * t))
        gait(t, [0.0, 0.5, 0.5, 0.0], 0.0, 0.18 * leg_len, 0.5, sway=0.3)   # stepping on the spot, diagonal pairs
    action("dance", 16, dance, ground=True)

    # leap: one bound through the air while frolicking. Goats pronk (stiff legs, arched back, a twist and a
    # head toss mid-air); Larry bounds (front legs tucked up, back legs kicked out behind, then reaching to land).
    def leap(t):
        up = S(math.pi * t)                                   # 0 at take-off and landing, 1 at the top
        if not fast:
            for leg in legs:                                  # stiff, straight legs, splayed a touch
                rx(f"{leg}_upper", (LEG if leg[0] == "F" else -LEG) * 10 * up)
            twist = S(TAU * t)
            rz("chest", 18 * twist); rz("hips", -18 * twist); ry("chest", 8 * twist)
            rx("chest", -CHEST * 10 * up); rx("hips", -HIP * 10 * up)          # back arched
            rx("neck", -NECK * 18 * up); rz("head", 25 * S(TAU * t + 0.6)); jaw(20 * up)
            rx("tail", TAIL * 35 * up); rz("tail", 25 * S(TAU * 2 * t))
        else:
            tuck = up
            ext = max(0.0, 1 - t / 0.25) + max(0.0, (t - 0.7) / 0.3)          # stretched out at take-off and landing
            rx("FL_upper", LEG * (55 * tuck + 20 * ext)); rx("FL_lower", -LEG * 90 * tuck)
            rx("FR_upper", LEG * (60 * tuck + 15 * ext)); rx("FR_lower", -LEG * 95 * tuck)
            rx("BL_upper", -LEG * (45 * (1 - tuck) + 10)); rx("BL_lower", LEG * 30 * tuck)
            rx("BR_upper", -LEG * (40 * (1 - tuck) + 15)); rx("BR_lower", LEG * 35 * tuck)
            rx("chest", -CHEST * 8 * up); rx("neck", -NECK * 12 * up); jaw(16 * up)
            rx("tail", TAIL * 30 * up); rz("tail", 20 * S(TAU * 2 * t))
    action("leap", 18, leap)

    # brace: sliding down a tilted phone, digging the hooves in: front legs stiff and reaching ahead, hind legs
    # bent under, leaning back, head up, mouth open; the front hooves scrabble a little
    def brace(t):
        rx("chest", -CHEST * 6); rx("hips", HIP * 8); rx("neck", -NECK * 16); jaw(18)
        front_on_ground(0.88)                    # sink until the stiff front legs reach the ground
        rx("tail", TAIL * 30); rz("tail", 12 * S(TAU * 2 * t))
        sc = 0.04 * leg_len * S(TAU * 3 * t)
        plant("FL", rest_foot["FL"].y - 0.28 * leg_len + sc, rest_foot["FL"].z)
        plant("FR", rest_foot["FR"].y - 0.25 * leg_len - sc, rest_foot["FR"].z)
        plant("BL", rest_foot["BL"].y - 0.12 * leg_len, rest_foot["BL"].z)
        plant("BR", rest_foot["BR"].y - 0.12 * leg_len, rest_foot["BR"].z)
    action("brace", 16, brace, ground=True)

    # box: up on the hind legs like a boxer (weight back over them), fists up in front of the chest, bobbing
    def box_pose(t, punch_l=0.0, punch_r=0.0):
        pb["root"].location.y -= 0.2 * leg_len
        lift(-0.12 * leg_len + 0.02 * leg_len * S(TAU * 2 * t))
        rx("hips", HIP * 38)
        rx("neck", NECK * 8); rx("head", NECK * 6); jaw(2)
        rz("chest", SIDE * 6 * (punch_l - punch_r))
        for leg, p, ph in (("FL", punch_l, 0.0), ("FR", punch_r, math.pi)):
            bob = 6 * S(TAU * 2 * t + ph)
            rx(f"{leg}_upper", LEG * (55 + bob + 45 * p)); rx(f"{leg}_lower", -LEG * (110 * (1 - p) + 10))
        rz("tail", 15 * S(TAU * 2 * t))
    action("box", 24, lambda t: box_pose(t), ground=True)

    # jab (left) and hook (right): the fist shoots out and comes back, the body turning into it
    action("jab", 12, lambda t: box_pose(t * 0.25, punch_l=min(1.0, S(math.pi * t) * 1.2)), ground=True)
    action("hook", 12, lambda t: (box_pose(t * 0.25, punch_r=min(1.0, S(math.pi * t) * 1.2)), rz("FR_upper", -SIDE * 25 * S(math.pi * t))), ground=True)

    # scoot (Larry): sat on his bottom, hauling himself along with his front legs, bum wiggling
    S_STRIDE, S_DUTY, S_FRAMES = 0.7 * leg_len, 0.55, 24
    def scoot(t):
        tilt = sit_tilt(6, 0.88)
        rx("hips", HIP * tilt); rx("chest", -CHEST * 6); rx("neck", NECK * 0.8 * (tilt - 20))
        rz("hips", 9 * S(TAU * 2 * t)); ry("hips", 5 * S(TAU * 2 * t))           # the wiggle
        rx("neck", -NECK * 8 + 4 * S(TAU * 2 * t)); rz("head", 6 * S(TAU * t)); jaw(8 + 6 * S(TAU * 2 * t))
        rz("tail", 20 * S(TAU * 2 * t + 1))
        front_on_ground(0.88)                               # a bit lower: the front legs need room to haul
        sit_hind()
        gait(t, [0.0, 0.5, 0, 0], S_STRIDE, 0.25 * leg_len, S_DUTY, which=("FL", "FR"))
    if fast: action("scoot", S_FRAMES, scoot)

    # how fast each gait travels, for the app (in model units/s, and in body heights/s as the app draws them)
    model_h = max(v.co.z for v in arm.children[0].data.vertices) - min(v.co.z for v in arm.children[0].data.vertices)
    speeds = {"walk": ground_speed(W_STRIDE, W_DUTY, W_FRAMES), "run": ground_speed(R_STRIDE, R_DUTY, R_FRAMES)}
    if fast: speeds["scoot"] = ground_speed(S_STRIDE, S_DUTY, S_FRAMES)
    print("IK misses", IK_MISSES[0])
    for n, (on, skate) in sorted(CONTACT.items()):
        print("CONTACT %-10s" % n, " ".join("%s %3d%%" % (l, round(100 * v)) for l, v in on.items()), " uneven glide %.4f" % skate)
    print("GAIT", who, "model_h", round(model_h, 3), {k: round(v, 3) for k, v in speeds.items()},
          "heights/s", {k: round(v * 1.15 / model_h, 3) for k, v in speeds.items()})


if __name__ == "__main__":
    a = sys.argv[sys.argv.index("--") + 1:]
    TEXTURE = a[3] if len(a) > 3 else None      # optional: the original model's texture, to export at full detail
    build(a[0], a[1], a[2])
