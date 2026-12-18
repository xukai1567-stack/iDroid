# SPDX-License-Identifier: GPL-3.0-or-later

# /// script
# requires-python = ">=3.11"
# ///
"""Writes the project's picture, an Android robot (head, body and arms) with an apple on
its belly, in the forms it is used in:

  app/res/drawable/ic_launcher_foreground.xml   the launcher icon: the green robot, the
                                                apple and the eyes white
  app/res/drawable/ic_launcher_monochrome.xml   one colour for themed icons: the apple and
                                                the eyes are holes
  assets/idroid-logo.svg                        the same picture for the web
  assets/idroid-boot.svg                        the app's boot animation for the web: an
                                                animated SVG (SMIL, no script, so it also
                                                runs in an <img>), in a loop

The shapes, numbers and the story's timing are those of
app/src/io/github/xukai1567/idroid/BootAnimation.java, in its units (the robot's body 168 wide,
x = 0 its middle); change them there and here together.

usage: uv run tools/gen_logo.py      (from anywhere; writes into the repository)
"""
import math
import os
import re

GREEN, WHITE = "#8B5CF6", "#F5F5F7"

# The robot.
HALF, BODY_TOP, BOTTOM, CORNER, HEAD_Y = 84, -44, 74, 34, -52
ARM_X, ARM, ARM_BOTTOM = 104, 24, 40
EYE_X, EYE_Y, EYE = 37, -90, 8.8
ANTENNA = ((40, -119), (56.4, -149.9))
ANTENNA_WIDTH = 8.4
# The apple, 200 wide around its own origin, clockwise from the dimple: (control, control,
# end) of each cubic; the bite (x, y, radius); where and how large it is on the belly.
START = (0, -58)
APPLE = [
    ((14, -58), (22, -84), (48, -84)),
    ((80, -84), (100, -52), (100, -10)),
    ((100, 38), (72, 96), (40, 96)),
    ((26, 96), (14, 88), (0, 88)),
    ((-14, 88), (-26, 96), (-40, 96)),
    ((-72, 96), (-100, 38), (-100, -10)),   # up the left side: the bite starts in this one
    ((-100, -52), (-80, -84), (-48, -84)),  # and ends in this one
    ((-22, -84), (-14, -58), (0, -58)),
]
BITE = (-116, -8, 38)
STALK = "M-4,-52C-5,-80 -11,-98 -21,-110L-10,-117C0,-100 5,-80 5,-52Z"
LEAF = "M-1,-86C8,-106 32,-117 50,-113C43,-96 23,-80 -1,-86Z"  # from inside the stalk
BELLY_X, BELLY_Y, APPLE_SCALE = 0, 22, 0.47

# In the icon's 108 x 108 canvas (the launcher shows its middle 72 x 72, masked): the
# picture's middle (it reaches from -150 to 74) at the canvas's, 0.24 dp to a unit.
UNIT, MIDDLE_Y = 0.24, -38


def lerp(a, b, u):
    return tuple(p + (q - p) * u for p, q in zip(a, b))


def split(curve, t):
    """The two halves of a cubic (four points) cut at t."""
    p0, p1, p2, p3 = curve
    a, b, c = lerp(p0, p1, t), lerp(p1, p2, t), lerp(p2, p3, t)
    d, e = lerp(a, b, t), lerp(b, c, t)
    f = lerp(d, e, t)
    return (p0, a, d, f), (f, e, c, p3)


def crossing(curve):
    """Where the cubic crosses the bite's circle (it does once)."""
    def outside(t):
        x, y = split(curve, t)[0][3]
        return math.hypot(x - BITE[0], y - BITE[1]) - BITE[2]
    lo, hi = 0.0, 1.0
    for _ in range(60):
        mid = (lo + hi) / 2
        if (outside(lo) > 0) == (outside(mid) > 0):
            lo = mid
        else:
            hi = mid
    return lo


def n(v):
    return f"{v:.2f}".rstrip("0").rstrip(".")


def cubic_to(curve):
    return "C" + " ".join(f"{n(x)},{n(y)}" for x, y in curve[1:])


def apple():
    """The apple's outline with the bite: an arc of the bite's circle between its two crossings."""
    out = [f"M{n(START[0])},{n(START[1])}"]
    at = START
    for i, (c1, c2, end) in enumerate(APPLE):
        curve = (at, c1, c2, end)
        if i == 5:
            before, _ = split(curve, crossing(curve))
            out.append(cubic_to(before))
        elif i == 6:
            _, after = split(curve, crossing(curve))
            r = n(BITE[2])
            out.append(f"A{r},{r} 0 0 0 {n(after[0][0])},{n(after[0][1])}")
            out.append(cubic_to(after))
        else:
            out.append(cubic_to(curve))
        at = end
    return "".join(out) + "Z"


def circle(x, y, r):
    return f"M{n(x - r)},{n(y)}A{n(r)},{n(r)} 0 1 0 {n(x + r)},{n(y)}A{n(r)},{n(r)} 0 1 0 {n(x - r)},{n(y)}Z"


HEAD = f"M{-HALF},{HEAD_Y}A{HALF},{HALF} 0 0 1 {HALF},{HEAD_Y}Z"
BODY = (f"M{-HALF},{BODY_TOP}L{HALF},{BODY_TOP}L{HALF},{BOTTOM - CORNER}"
        f"A{CORNER},{CORNER} 0 0 1 {HALF - CORNER},{BOTTOM}L{-HALF + CORNER},{BOTTOM}"
        f"A{CORNER},{CORNER} 0 0 1 {-HALF},{BOTTOM - CORNER}Z")
def arm(side):
    x, r = side * ARM_X, ARM / 2
    return (f"M{n(x - r)},{n(BODY_TOP + r)}A{n(r)},{n(r)} 0 0 1 {n(x + r)},{n(BODY_TOP + r)}L{n(x + r)},{n(ARM_BOTTOM - r)}"
            f"A{n(r)},{n(r)} 0 0 1 {n(x - r)},{n(ARM_BOTTOM - r)}Z")


ARMS = arm(-1) + arm(1)
EYES = circle(-EYE_X, EYE_Y, EYE) + circle(EYE_X, EYE_Y, EYE)
ANTENNAE = "".join(f"M{n(s * a[0])},{n(a[1])}L{n(s * b[0])},{n(b[1])}" for s in (-1, 1) for a, b in (ANTENNA,))


def fill(colour, data, even_odd=False):
    rule = ' android:fillType="evenOdd"' if even_odd else ""
    return f'<path android:fillColor="{colour}"{rule} android:pathData="{data}" />'


def stroke(colour, data):
    return (f'<path android:strokeColor="{colour}" android:strokeWidth="{n(ANTENNA_WIDTH)}"'
            f' android:strokeLineCap="round" android:pathData="{data}" />')


def on_belly(lines):
    """A group that puts paths in the apple's units onto the robot's belly."""
    inner = "\n".join("            " + line for line in lines)
    return (f'<group android:translateX="{n(BELLY_X)}" android:translateY="{n(BELLY_Y)}"'
            f' android:scaleX="{APPLE_SCALE}" android:scaleY="{APPLE_SCALE}">\n{inner}\n        </group>')


def drawable(what, lines):
    body = "\n".join("        " + line for line in lines)
    return f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Written by tools/gen_logo.py: the picture the boot animation ends on, {what}. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <group
        android:translateX="54"
        android:translateY="{n(54 - MIDDLE_Y * UNIT)}"
        android:scaleX="{UNIT}"
        android:scaleY="{UNIT}">
{body}
    </group>
</vector>
"""


def placed(data):
    """Path data in the apple's units, in the robot's (absolute commands M L C A Z only)."""
    out = []
    for cmd, args in re.findall(r"([MLCAZ])([^MLCAZ]*)", data):
        v = [float(x) for x in re.findall(r"-?\d*\.?\d+", args)]
        if cmd == "A":
            out.append(f"A{n(v[0] * APPLE_SCALE)},{n(v[1] * APPLE_SCALE)} {n(v[2])} {int(v[3])} {int(v[4])} "
                       f"{n(v[5] * APPLE_SCALE + BELLY_X)},{n(v[6] * APPLE_SCALE + BELLY_Y)}")
        elif cmd == "Z":
            out.append("Z")
        else:
            pts = [(v[k] * APPLE_SCALE + BELLY_X, v[k + 1] * APPLE_SCALE + BELLY_Y) for k in range(0, len(v), 2)]
            out.append(cmd + " ".join(f"{n(x)},{n(y)}" for x, y in pts))
    return "".join(out)


# ---- for the web ------------------------------------------------------------------------

BLACK = "#000000"
CREDIT = ("The Android robot is reproduced or modified from work created and shared by Google and used "
          "according to terms described in the Creative Commons 3.0 Attribution License. "
          "The apple is the iDroid project's own drawing.")
# The frame is 400 x 400 units with rounded corners. At rest the robot is in its middle;
# while the apple is outside the robot the frame looks higher, where the apple is.
FRAME, FRAME_CORNER, REST_Y, ACTION_Y = 400, 44, 38, 102

# The story (BootAnimation.java), in seconds, and then, for the loop: it waits, goes dark
# and starts again.
ROBOT_IN = 0.5
APPLE_IN, CATCH = 0.65, 1.05   # the apple drops into the left hand, raised from RAISE to RAISED
RAISE, RAISED = 0.5, 0.95
WIND, FLICK = 1.72, 1.87       # the hand dips, then flicks the apple up at HOP
LOOK = 0.8
OPEN, OPENED = 1.5, 1.9
HOP, SWALLOWED = 1.95, 2.5
SHUT, SHUT_END = 2.5, 2.7
SHOW, SHOWN = 3.1, 3.7
INTRO = 4.3
BLINKS = (1.3, 3.95)
BLINK_EVERY, BREATH = 4.2, 2.8
LID_OPEN, ARMS_UP = 62, 26
HOLD, THROWN = 135, 160        # the left arm's turn holding the apple, and at the throw
ARM_LENGTH, ON_HAND = 60, (10, -53)  # shoulder to the hand's middle; the apple's origin from it
DROP_Y, OVER_X, OVER_Y = -330, -50, -330
PAN, PANNED = 2.75, 3.6
DARK, CYCLE = 8.4, 9.0
RATE = 120  # samples a second; a value is written where a straight line between its neighbours would miss it


def seg(t, a, b):
    return max(0.0, min(1.0, (t - a) / (b - a)))


def smooth(u):
    return u * u * (3 - 2 * u)


def cubic_out(u):
    return 1 - (1 - u) ** 3


def back_out(u):
    v = u - 1
    return 1 + v * v * (2.7 * v + 1.7)


def ring(dt, damping, speed):
    return 0.0 if dt < 0 or dt > 0.8 else math.exp(-damping * dt) * math.cos(speed * dt)


def mix(a, b, u):
    return a + (b - a) * u


def left_arm(t):
    """The left arm's turn, clockwise (outward and up): it raises the hand, catches, dips and throws."""
    if t < WIND:
        dt = t - CATCH
        catch = -14 * math.exp(-6 * dt) * math.sin(14 * dt) if 0 <= dt < 0.6 else 0.0
        return HOLD * back_out(seg(t, RAISE, RAISED)) + catch
    if t < FLICK:
        return HOLD - 12 * smooth(seg(t, WIND, FLICK))
    if t < HOP:
        return mix(HOLD - 12, THROWN, smooth(seg(t, FLICK, HOP)))
    return THROWN * (1 - smooth(seg(t, HOP, SHUT_END)))


def in_hand(t):
    a = math.radians(left_arm(t))
    return (-ARM_X - ARM_LENGTH * math.sin(a) + ON_HAND[0], BODY_TOP + ARM / 2 + ARM_LENGTH * math.cos(a) + ON_HAND[1])


def approach(t):
    """The apple before it is inside: (x, y), turn, scale."""
    t = min(max(t, APPLE_IN), SWALLOWED)
    turn = 0.0
    if t < CATCH:
        (x, y_land) = in_hand(CATCH)
        y = mix(DROP_Y, y_land, seg(t, APPLE_IN, CATCH) ** 2)
    elif t < HOP:
        x, y = in_hand(t)
    else:
        u = seg(t, HOP, SWALLOWED)
        v, (x0, y0) = 1 - u, in_hand(HOP)
        x = v * v * x0 + 2 * u * v * OVER_X + u * u * BELLY_X
        y = v * v * y0 + 2 * u * v * OVER_Y + u * u * BELLY_Y
        turn = -24 * math.sin(math.pi * u)
    return (x, y), turn, APPLE_SCALE


def lid(t):
    if t < SHUT:
        return LID_OPEN * back_out(seg(t, OPEN, OPENED))
    dt = t - SHUT_END
    if dt <= 0:
        return LID_OPEN * (1 - seg(t, SHUT, SHUT_END) ** 2)
    return 5 * math.exp(-9 * dt) * abs(math.sin(17 * dt)) if dt < 0.5 else 0.0


def eyes_open(t):
    blink = 1.0 if t < INTRO else abs((t - INTRO) % BLINK_EVERY - BLINK_EVERY / 2)
    blink = min([blink] + [abs(t - at) for at in BLINKS])
    return smooth(blink / 0.08) if blink < 0.08 else 1.0


def robot_scale(t):
    grow, gulp = 0.94 + 0.06 * cubic_out(seg(t, 0, ROBOT_IN)), ring(t - SHUT_END, 7, 16)
    return grow * (1 + 0.035 * gulp), grow * (1 - 0.05 * gulp)


def belly_opacity(t):
    breath = 0 if t < INTRO else 0.5 - 0.5 * math.cos(2 * math.pi * (t - INTRO) / BREATH)
    return smooth(seg(t, SHOW, SHOW + 0.3)) * (1 - 0.22 * breath)


TRACKS = {  # what moves: its value at a time (a number or a tuple) and how far off a written value may be
    "fade": (lambda t: 1 - smooth(seg(t, DARK, CYCLE - 0.1)), 0.004),
    "pan": (lambda t: (0, mix(ACTION_Y, REST_Y, smooth(seg(t, PAN, PANNED)))), 0.15),
    "approach-opacity": (lambda t: smooth(seg(t, APPLE_IN, APPLE_IN + 0.2)) if APPLE_IN <= t < SWALLOWED else 0.0, 0.004),
    "approach-at": (lambda t: approach(t)[0], 0.15),
    "approach-turn": (lambda t: approach(t)[1], 0.15),
    "approach-scale": (lambda t: approach(t)[2], 0.002),
    "robot-opacity": (lambda t: cubic_out(seg(t, 0, ROBOT_IN)), 0.004),
    "robot-scale": (robot_scale, 0.0008),
    "lid": (lid, 0.15),
    "look": (lambda t: tuple(k * smooth(seg(t, LOOK, LOOK + 0.2)) * (1 - smooth(seg(t, HOP + 0.2, SWALLOWED))) for k in (-4, -3)), 0.05),
    "eyes": (lambda t: (1, eyes_open(t)), 0.01),
    "left-arm": (left_arm, 0.15),
    "right-arm": (lambda t: ARMS_UP * back_out(seg(t, OPEN, OPENED)) * (1 - smooth(seg(t, SHUT, SHUT_END + 0.25))), 0.15),
    "belly-scale": (lambda t: mix(0.7, 1, back_out(seg(t, SHOW, SHOWN))) * APPLE_SCALE, 0.002),
    "belly-opacity": (belly_opacity, 0.004),
}


def keyframes(name):
    """(keyTimes, values as tuples) of a track over one cycle."""
    f, tolerance = TRACKS[name]
    last = round(CYCLE * RATE)
    samples = []
    for i in range(last + 1):
        v = f(i / RATE)
        samples.append(v if isinstance(v, tuple) else (v,))
    kept, i = [0], 0
    while i < last:  # the farthest sample a straight line from sample i reaches without missing one between
        j = i + 1
        while j < last:
            a, b = samples[i], samples[j + 1]
            if any(abs(mix(p, q, (k - i) / (j + 1 - i)) - r) > tolerance
                   for k in range(i + 1, j + 1) for p, q, r in zip(a, b, samples[k])):
                break
            j += 1
        kept.append(j)
        i = j
    return [k / last for k in kept], [samples[k] for k in kept]


def animate(name, attribute=None, kind=None, wrap=lambda v: v):
    """The SMIL element that runs a track: on an attribute, or on the transform as `kind`."""
    times, values = keyframes(name)
    digits = 4 if TRACKS[name][1] < 0.001 else 3 if TRACKS[name][1] < 0.02 else 1
    def number(x):
        return f"{x:.{digits}f}".rstrip("0").rstrip(".") if "." in f"{x:.{digits}f}" else f"{x:.{digits}f}"
    common = (f'dur="{n(CYCLE)}s" repeatCount="indefinite" '
              f'keyTimes="{";".join(f"{t:.4f}".rstrip("0").rstrip(".") for t in times)}" '
              f'values="{";".join(" ".join(number(x) for x in wrap(v)) for v in values)}"')
    if kind:
        return f'<animateTransform attributeName="transform" type="{kind}" {common}/>'
    return f'<animate attributeName="{attribute}" {common}/>'


def svg_fill(colour, data):
    return f'<path fill="{colour}" d="{data}"/>'


def apple_svg():
    return svg_fill(WHITE, apple() + STALK + LEAF)


def antennae_svg():
    return f'<path stroke="{GREEN}" stroke-width="{n(ANTENNA_WIDTH)}" stroke-linecap="round" fill="none" d="{ANTENNAE}"/>'


def svg(label, body):
    half = FRAME // 2
    return f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="{-half} {-half} {FRAME} {FRAME}" width="{FRAME}" height="{FRAME}" role="img" aria-label="{label}">
<!-- Written by tools/gen_logo.py. -->
<title>{label}</title>
<desc>{CREDIT}</desc>
<rect x="{-half}" y="{-half}" width="{FRAME}" height="{FRAME}" rx="{FRAME_CORNER}" fill="{BLACK}"/>
{body}
</svg>
"""


def logo_svg():
    return svg("iDroid: an Android robot with an apple on its belly", f"""<g transform="translate(0 {REST_Y})">
{antennae_svg()}
{svg_fill(GREEN, HEAD + BODY + ARMS)}
{svg_fill(WHITE, EYES)}
<g transform="translate({n(BELLY_X)} {n(BELLY_Y)}) scale({APPLE_SCALE})">{apple_svg()}</g>
</g>""")


def boot_svg():
    """The animation. Where SMIL does not run what is left is the logo: the attributes are those of the end."""
    def arm_svg(side):
        pivot = (side * ARM_X, BODY_TOP + ARM / 2)
        track = "left-arm" if side < 0 else "right-arm"
        return f'<path fill="{GREEN}" d="{arm(side)}">{animate(track, kind="rotate", wrap=lambda v: (-side * v[0],) + pivot)}</path>'
    return svg("iDroid boot animation: an Android robot catches an apple and swallows it", f"""<g>{animate("fade", "opacity")}
<g transform="translate(0 {REST_Y})">{animate("pan", kind="translate")}
<g opacity="0">{animate("approach-opacity", "opacity")}
<g>{animate("approach-at", kind="translate")}<g>{animate("approach-turn", kind="rotate")}<g>{animate("approach-scale", kind="scale")}
{apple_svg()}
</g></g></g></g>
<g>{animate("robot-opacity", "opacity")}
<g transform="translate(0 {BOTTOM})"><g>{animate("robot-scale", kind="scale")}<g transform="translate(0 {-BOTTOM})">
<g>{animate("lid", kind="rotate", wrap=lambda v: (v[0], HALF, HEAD_Y))}
{antennae_svg()}
{svg_fill(GREEN, HEAD)}
<g>{animate("look", kind="translate")}<g transform="translate(0 {EYE_Y})"><g>{animate("eyes", kind="scale")}<g transform="translate(0 {-EYE_Y})">
{svg_fill(WHITE, EYES)}
</g></g></g></g>
</g>
{svg_fill(GREEN, BODY)}
{arm_svg(-1)}
{arm_svg(1)}
<g transform="translate({n(BELLY_X)} {n(BELLY_Y)})">{animate("belly-opacity", "opacity")}<g transform="scale({APPLE_SCALE})">{animate("belly-scale", kind="scale")}
{apple_svg()}
</g></g>
</g></g></g>
</g>
</g>
</g>""")


def main():
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    out = os.path.join(root, "app/res/drawable")
    os.makedirs(os.path.join(root, "assets"), exist_ok=True)
    with open(os.path.join(root, "assets/idroid-logo.svg"), "w") as f:
        f.write(logo_svg())
    with open(os.path.join(root, "assets/idroid-boot.svg"), "w") as f:
        f.write(boot_svg())
    with open(f"{out}/ic_launcher_foreground.xml", "w") as f:
        f.write(drawable("in its colours", [
            stroke(GREEN, ANTENNAE), fill(GREEN, HEAD), fill(WHITE, EYES), fill(GREEN, BODY), fill(GREEN, ARMS),
            on_belly([fill(WHITE, apple()), fill(WHITE, STALK), fill(WHITE, LEAF)]),
        ]))
    # One colour: what is white above is a hole here. The apple's parts go into the body's
    # path as holes, so they are written in the robot's units.
    with open(f"{out}/ic_launcher_monochrome.xml", "w") as f:
        f.write(drawable("in one colour", [
            stroke(WHITE, ANTENNAE), fill(WHITE, HEAD + EYES, True), fill(WHITE, ARMS),
            fill(WHITE, BODY + placed(apple()) + placed(STALK) + placed(LEAF), True),
        ]))


if __name__ == "__main__":
    main()
