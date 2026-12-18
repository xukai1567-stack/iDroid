#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read previews and stills from each Camera2 stream of a foreground iDroid app."""
import argparse
import json
import struct
import subprocess


def check_stream(run_as, name, mode, shots):
    with subprocess.Popen([*run_as, "toybox", "nc", "-W", "8", "-U", "files/camera.sock"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as link:
        try:
            link.stdin.write(bytes([mode]))
            link.stdin.flush()
            pw, ph, sw, sh = struct.unpack("<4I", link.stdout.read(16))
            for w, h in ((pw, ph), (sw, sh)):
                if min(w, h) < 2 or (w | h) & 1 or w * h > 4096 * 3072:
                    raise ValueError(f"{name} announced invalid dimensions {w} × {h}")
            previews, previous, stills = 0, None, 0
            for _ in range(80):
                kind, timestamp = struct.unpack("<BQ", link.stdout.read(9))
                if kind not in (0, 1):
                    raise ValueError(f"{name} sent unknown frame kind {kind}")
                w, h = (sw, sh) if kind else (pw, ph)
                length = w * h * 3 // 2
                if len(link.stdout.read(length)) != length:
                    raise EOFError(f"{name} closed mid-frame")
                if kind:
                    stills += 1
                    if previews < 6 or stills > shots:
                        raise RuntimeError(f"{name} sent an unrequested still")
                else:
                    if previous is not None and timestamp <= previous:
                        raise ValueError(f"{name} preview timestamp did not advance")
                    previous = timestamp
                    previews += 1
                    if previews == 6:
                        link.stdin.write(b"\x01" * shots)
                        link.stdin.flush()
                if stills == shots and previews >= 10:
                    print(f"{name}: {previews} previews at {pw} × {ph}, {stills} still(s) at {sw} × {sh}")
                    return
            raise RuntimeError(f"{name}: {stills}/{shots} stills and {previews} previews")
        finally:
            link.terminate()


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--package", default="io.github.xukai1567.idroid")
parser.add_argument("--burst", action="store_true", help="request two stills in one write")
args = parser.parse_args()
run_as = ["adb", "shell", "-T", "run-as", args.package]
inventory = json.loads(subprocess.check_output([*run_as, "cat", "files/camera-capabilities.json"]))
lenses = [(name, mode) for name, mode in (("Back Camera", 5), ("Front Camera", 7)) if name in inventory]
if not lenses:
    parser.exit(message="No front or rear YUV camera in the inventory.\n")
for name, mode in [*lenses, lenses[0]]:
    check_stream(run_as, name, mode, 2 if args.burst else 1)
