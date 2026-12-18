#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run the guest -> Android AVC decoder -> guest IOSurface probe on a prepared iPhone guest."""
import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def sample():
    """A moving square with non-neutral chroma in a single-slice IP sequence."""
    raw = bytearray()
    for i in range(12):
        for scale, bg, fg in ((1, 32, 192), (2, 128, 64), (2, 128, 192)):
            width, height, size = 304 // scale, 192 // scale, 16 // scale
            x = (16 + 24 * i) // scale
            y = (8 + 32 * (i % 6)) // scale
            plane = bytearray([bg]) * (width * height)
            for line in range(y, y + size):
                start = line * width + x
                plane[start:start + size] = bytes([fg]) * size
            raw.extend(plane)
    stream = subprocess.check_output([
        "ffmpeg", "-v", "error", "-f", "rawvideo", "-pix_fmt", "yuv420p", "-s", "304x192",
        "-r", "25", "-i", "pipe:0", "-c:v", "libx264", "-profile:v", "baseline", "-threads", "1",
        "-x264-params", "keyint=12:scenecut=0:bframes=0:slices=1", "-f", "h264", "pipe:1"
    ], input=raw)
    units = [n for n in re.split(rb"\x00\x00\x00?\x01", stream) if n and n[0] & 31 != 6]
    if [n[0] & 31 for n in units] != [7, 8, 5] + [1] * 11:
        raise ValueError("Expected SPS, PPS, one IDR and eleven P slices")
    lines = []
    for i, unit in enumerate(units):
        data = ",".join(map(str, b"\0\0\0\1" + unit))
        lines.append(f"static const unsigned char nal{i}[] = {{{data}}};")
    lines.append("static const struct { const unsigned char *bytes; uint32_t size; } units[] = {")
    lines.extend(f"  {{nal{i}, sizeof nal{i}}}," for i in range(len(units)))
    return "\n".join(lines) + "\n};\n"


def build_guest(tmp):
    (tmp / "sample.h").write_text(sample(), encoding="ascii")
    guest = tmp / "avc"
    subprocess.run(["xcrun", "-sdk", "iphoneos", "clang", "-arch", "arm64e",
                    "-miphoneos-version-min=27.0", "-O2", "-Wall", "-Wextra", "-I", tmp,
                    HERE / "guest.c", "-framework", "CoreFoundation", "-framework", "CoreVideo",
                    "-framework", "IOSurface", "-o", guest], check=True)
    subprocess.run(["codesign", "-f", "-s", "-", guest], check=True)
    return guest


def build_host(tmp, sdk):
    jar = sdk / "platforms/android-36/android.jar"
    d8 = max(sdk.glob("build-tools/*/lib/d8.jar"),
             key=lambda p: tuple(map(int, re.findall(r"\d+", p.parents[1].name))), default=None)
    if not jar.is_file() or not d8:
        raise RuntimeError("Install Android SDK Platform 36 and Android SDK Build-Tools")
    subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-cp", jar, "-d", tmp,
                    ROOT / "app/src/io/github/xukai1567/idroid/CameraYuv.java", HERE / "AvcProbe.java"], check=True)
    subprocess.run(["java", "-cp", d8, "com.android.tools.r8.D8", "--min-api", "29", "--lib", jar,
                    "--output", tmp, *tmp.rglob("*.class")], check=True)
    return tmp / "classes.dex"


def device(package, guest, dex):
    serial = os.environ.get("ANDROID_SERIAL") or subprocess.check_output(
        ["adb", "get-serialno"], timeout=15, text=True).strip()
    adb = ["adb", "-s", serial]

    def shell(*args):
        return subprocess.check_output([*adb, "shell", "-T", shlex.join(args)], timeout=15, text=True).strip()

    def app(*args):
        return shell("run-as", package, *args)

    def staging_dir(run, parent):
        prefix = parent + "/avc."
        path = run("mktemp", "-d", prefix + "XXXXXXXX")
        if not re.fullmatch(re.escape(prefix) + r"[a-zA-Z0-9]{8}", path):
            raise RuntimeError("Unexpected staging directory")
        cleanup.callback(run, "rm", "-rf", path)
        return path

    # Use the installed kernel with its matching firmware and a fresh --scratch.
    # No launchd, daemon changes, custom kernel or app restart.
    apk = shell("pm", "path", package)
    if not apk.startswith("package:") or not apk.endswith("/base.apk") or "\n" in apk:
        raise RuntimeError(f"Expected a single APK for {package}")
    kernel = apk[8:-len("base.apk")] + "lib/arm64/libikernel.so"
    app("test", "-x", kernel)
    app("test", "-f", "files/root/sbin/launchd")
    app("test", "!", "-L", "files/root/private/var/tmp")
    with ExitStack() as cleanup:
        stage = staging_dir(shell, "/data/local/tmp")
        tmp = staging_dir(app, "files/root/private/var/tmp")
        scratch = staging_dir(app, "cache")
        for local, name in ((dex, "classes.dex"), (guest, "avc")):
            subprocess.run([*adb, "push", local, stage + "/" + name], timeout=30, check=True,
                           stdout=subprocess.DEVNULL)
        shell("chmod", "400", stage + "/classes.dex")
        install = ["run-as", package, "sh", "-c", f"cat > {tmp}/avc && chmod 700 {tmp}/avc"]
        subprocess.run([*adb, "shell", "-T", shlex.join(install) + f" < {stage}/avc"], timeout=15, check=True)
        # 在 run-as 之后启动内层 timeout，这样它和客体属于相同 UID。
        command = ["env", "CLASSPATH=" + stage + "/classes.dex", "timeout", "-s", "KILL", "45",
                   "app_process", "/system/bin", "io.github.xukai1567.idroid.AvcProbe",
                   "run-as", package, "timeout", "-s", "KILL", "35", kernel, "--root", "files/root",
                   "--panel-port", "0", "--scratch", scratch, tmp[len("files/root"):] + "/avc"]
        result = subprocess.run([*adb, "shell", "-T", shlex.join(command)], timeout=60,
                                stdout=subprocess.PIPE, text=True)
        print(result.stdout, end="")
        result.check_returncode()
        if "ok AVC frames=12" not in result.stdout.splitlines():
            raise RuntimeError("No AVC round-trip confirmation")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", default="io.github.xukai1567.idroid")
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--build-guest", type=Path, help="only build the guest and save it here")
    group.add_argument("--guest", type=Path, help="use a trusted local build of guest.c instead of xcrun")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as directory:
        tmp = Path(directory)
        if args.build_guest:
            shutil.copyfile(build_guest(tmp), args.build_guest)
            return
        if not os.environ.get("ANDROID_HOME"):
            parser.error("set ANDROID_HOME to the Android SDK directory")
        if args.guest and not args.guest.is_file():
            parser.error("--guest must point to an existing build of guest.c")
        device(args.package, args.guest or build_guest(tmp), build_host(tmp, Path(os.environ["ANDROID_HOME"])))


if __name__ == "__main__":
    main()
