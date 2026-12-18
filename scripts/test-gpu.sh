#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later

# Runs a guest test program (tests/guest, build/guest) on the device with a GPU's host of
# its own beside it, next to whatever system runs there: its own ikernel, host, socket and
# scratch directory, all of this build (build/android, build/gpu), the root read as it is.
#   scripts/test-gpu.sh [ikernel options] /usr/local/bin/PROGRAM [args]
#       e.g. scripts/test-gpu.sh /usr/local/bin/metaltri    (draws a triangle, reads it back)
#   scripts/test-gpu.sh --record [ikernel options] /usr/local/bin/PROGRAM [args]
#       no host: the Metal bundle is answered from the record of a device (gpu/record), which
#       is enough to make a device object and nothing more (metaldev); runs on the emulator too
#   scripts/test-gpu.sh --script gpu/tests/stress.sh
#       one of the device's own test scripts (gpu/tests), in the same place
# IDROID_TARGET says whose firmware (scripts/device.sh):
#   shell (default)  the root in /data/local/tmp/idroid, as adb's shell user; the programs go
#                    to /data/local/tmp/idroid-gpu/test
#   app              the app's own, as the app's user (run-as): the one copy of the firmware a
#                    device with the app has. The programs go to the app's files/dev (the
#                    library without its debug information, 12 MB). Nothing of the package is
#                    used, so a change needs no new package to be tried.
# The Metal bundle is the root's, which a system of this root uses too: the build's is put
# there where it differs, unless that system is running (the app puts its package's back at
# every boot). BUNDLE=keep runs with the root's as it is.
# Logs: build/gpu/guest.log (ikernel and the program), build/gpu/host.log (the host).
set -eu
. "$(dirname "$0")/../gpu/env.sh"
gpu_target
MODE=run
case "${1:-}" in
    --record) MODE=record; shift ;;
    --script) MODE=script; SCRIPT=$2; shift 2 ;;
esac
ROOT=$D/root
mkdir -p "$GPU_OUT/tmp"
LIB=$GPU_OUT/host/lib/libreims_vgpu.so
if [ "${IDROID_TARGET:-shell}" = app ]; then
    T=$DEV
    SOCKET=${GPU_SOCKET:-@io.github.xukai1567.idroid.gpu-test}
    [ "$GPU_OUT/tmp/libreims_vgpu.so" -nt "$LIB" ] || "$NDK_BIN/llvm-strip" -o "$GPU_OUT/tmp/libreims_vgpu.so" "$LIB"
    LIB=$GPU_OUT/tmp/libreims_vgpu.so
else
    T=$GPU_DEV/test
    SOCKET=${GPU_SOCKET:-@idroid-gpu-test}
fi
IK=$T/ikernel
HOST=$T/bin/gpu-host
B=$ROOT/System/Library/Extensions/reims-graphics.bundle
dsh "mkdir -p $T/bin $T/lib $T/tmp $ROOT/usr/local/bin"
dstop $IK $HOST  # what an earlier run left running
dput "$REPO/build/android/ikernel" $IK
dput "$GPU_OUT/host/bin/gpu-host" $HOST
dput "$GPU_OUT/host/bin/reims-vgpu-compile" $T/bin/reims-vgpu-compile
dput "$LIB" $T/lib/libreims_vgpu.so
dput "$REPO/gpu/record/adreno840.igdv" $T/adreno840.igdv
same=1
for f in reims-graphics Info.plist _CodeSignature/CodeResources; do
    [ "$(dsh "md5sum $B/$f 2>/dev/null" | cut -d' ' -f1)" = "$(md5 -q "$GPU_OUT/bundle/reims-graphics.bundle/$f")" ] || same=0
done
if [ $same = 0 ] && [ "${BUNDLE:-}" != keep ]; then
    if dsystem; then
        echo "the root's Metal bundle is not this build's, and its system is running: stop it," >&2
        echo "or give it this build (app: scripts/build-apk.sh, adb install -r, open the app)," >&2
        echo "or BUNDLE=keep for the test with the root's" >&2
        exit 1
    fi
    dsh "mkdir -p $B/_CodeSignature && rm -f $B/wire-version-*"
    for f in $(cd "$GPU_OUT/bundle/reims-graphics.bundle" && find . -type f | sed 's|^\./||'); do
        dput "$GPU_OUT/bundle/reims-graphics.bundle/$f" "$B/$f"
    done
fi
# The test programs, all of them (the device's scripts run several).
(cd "$REPO/build/guest" && COPYFILE_DISABLE=1 tar cf - --exclude '*.dSYM' .) | adb exec-in $AS tar xf - -C $ROOT/usr/local/bin

# What runs on the device, as the owner of the place. A script of gpu/tests gets the same
# names: T (its directory, the one it is in), IK, HOST, ROOT, SOCKET, `host_start` and
# `host_stop`.
{
    cat <<HEAD
T=$T IK=$IK HOST=$HOST ROOT=$ROOT SOCKET=$SOCKET
HOST_FLAGS='${HOST_FLAGS--v}'
HEAD
    cat <<'BODY'
cd $T || exit 1
host_start() {  # the host, listening; its pid in H
    rm -f test-host.log
    HOME=$T TMPDIR=$T/tmp $HOST $HOST_FLAGS $SOCKET > test-host.log 2>&1 < /dev/null &
    H=$!
    i=0; until grep -q 'listening on' test-host.log 2>/dev/null || [ $i -ge 100 ]; do sleep 0.1; i=$((i+1)); done
    grep -q 'listening on' test-host.log || { echo 'the host did not start'; cat test-host.log; exit 1; }
}
host_stop() { kill $H 2>/dev/null; }
mkdir -p s0
BODY
    case $MODE in
        record) echo '$IK --root $ROOT --scratch $T/s0 --panel-port 0 --gpu-record $T/adreno840.igdv "$@" > guest.log 2>&1; echo "exit $?"' ;;
        run) echo 'host_start; $IK --root $ROOT --scratch $T/s0 --panel-port 0 --gpu $SOCKET "$@" > guest.log 2>&1; echo "exit $?"; sleep 1; host_stop' ;;
        script) cat "$SCRIPT" ;;
    esac
} > "$GPU_OUT/tmp/test.sh"
adb push -q "$GPU_OUT/tmp/test.sh" /data/local/tmp/idroid-gpu-test.sh
# shellcheck disable=SC2086
adb shell $AS sh /data/local/tmp/idroid-gpu-test.sh "$@"
adb shell rm -f /data/local/tmp/idroid-gpu-test.sh
adb exec-out $AS cat $T/guest.log > "$GPU_OUT/guest.log" 2>/dev/null || true
adb exec-out $AS cat $T/test-host.log > "$GPU_OUT/host.log" 2>/dev/null || true
