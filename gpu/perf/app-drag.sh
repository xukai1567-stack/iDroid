#!/bin/bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Start on the guest Home Screen in portrait. Report GPU host deliveries to
# the app, excluding the first log interval which includes time before touch.
set -euo pipefail
case ${1:-home} in
    home|widgets) ;;
    *) echo "usage: $0 [home|widgets]" >&2; exit 2 ;;
esac
adb shell -T sh -s "${1:-home}" <<'ANDROID' | awk '
# SurfaceFlinger keeps a short rolling history. Only count new presentations.
$1 == "battery" { printf "Battery temperature %.1f C\n", $2 / 10 }
$1 == "before" { cutoff = $2 }
$1 == "present" && $2 > cutoff && $2 < 9e18 {
    if (last && $2 > last) {
        gap = ($2 - last) / 1e6
        sum += gap
        # Insertion sort for the percentiles (at most 127 intervals).
        i = ++samples
        while (i > 1 && gaps[i-1] > gap) { gaps[i] = gaps[i-1]; i-- }
        gaps[i] = gap
    }
    last = $2
}
/the display: [0-9]+ frames to the app in/ {
    if (++intervals == 1) next
    frames += $4
    seconds += $10
    printf "%.1f ", $4 / $10
}
# --trace-draws names pipelines and dispatches. A buffer time covers all
# of its passes, so count shader occurrences separately from the timing.
/^gpu-host: cb [0-9]+ backboardd: .* ran / {
    line = $0
    while (match(line, /[{[][^]}]*(blur|downsample)[^]}]*[]}]/)) {
        name = substr(line, RSTART + 1, RLENGTH - 2)
        shaders[name]++
        line = substr(line, RSTART + RLENGTH)
    }
}
/the GPU: [0-9]+ backboardd: .* render passes,/ {
    gpu_ms += $12
    completed += $6
    for (i = 2; i < NF; i++) {
        if ($i == "posted") buffers += $(i+1)
        if ($i == "render") passes += $(i-1)
    }
}
/gpu-host: swaps: .*mean wait/ {
    swaps += $3
    wait_ms += $3 * $7
    copy_ms += $3 * $10
}
END {
    if (intervals < 3) { print "Too few display samples" > "/dev/stderr"; exit 1 }
    printf "\n%d frames in %.2f s, %.1f FPS delivered to the app\n", frames, seconds, frames / seconds
    if (samples > 1) {
        median = gaps[int((samples+1)/2)]
        if (samples % 2 == 0) median = (median + gaps[samples/2+1])/2
        printf "SurfaceFlinger last %d gaps: %.1f FPS, median %.1f ms, p95 %.1f ms\n", \
            samples, 1000*samples/sum, median, gaps[int((95*samples+99)/100)]
    }
    if (buffers) printf "%.1f render passes per compositor buffer\n", passes / buffers
    if (completed) printf "%.2f ms GPU time per completed compositor buffer\n", gpu_ms / completed
    if (swaps) printf "Mean swap wait %.2f ms, copy %.2f ms\n", wait_ms / swaps, copy_ms / swaps
    for (name in shaders) printf "%d pipeline binds: %s\n", shaders[name], name
}'
set -e
size=$(wm size | awk '/size: [0-9]+x[0-9]+$/ {s=$NF} END {print s}')
w=${size%x*}
h=${size#*x}
[ "$w" -gt 0 ] && [ "$h" -gt "$w" ] || { echo "Expected portrait dimensions" >&2; exit 1; }
log() { run-as io.github.xukai1567.idroid "$@" files/gpu-host.log; }
drag() {
    dumpsys window | grep mCurrentFocus | grep -qE 'dev[.]idroid[.]panel/(dev[.]idroid[.]panel)?[.]MainActivity' ||
        { echo "iDroid lost focus" >&2; exit 1; }
    input swipe "$1" "$y" "$2" "$y" 850
}
left=$((w * 18 / 100))
right=$((w - left))
y=$((h * 58 / 100))
if [ "$1" = widgets ]; then
    tmp=$left
    left=$right
    right=$tmp
fi
dumpsys battery | awk '$1 == "temperature:" {print "battery", $2}'
layer=$(dumpsys SurfaceFlinger --list | grep -oE 'iDroid panel#[0-9]+' | head -1)
if [ -n "$layer" ]; then
    dumpsys SurfaceFlinger --latency "$layer" | awk 'NF == 3 && $2 > max && $2 < 9e18 {max=$2} END {printf "before %.0f\n", max}'
fi
start=$(log stat -c %s)
for i in 1 2 3 4 5 6; do
    drag "$right" "$left"
    drag "$left" "$right"
done
log tail -c +$((start + 1))
if [ -n "$layer" ]; then
    dumpsys SurfaceFlinger --latency "$layer" | awk 'NF == 3 {print "present", $2}'
fi
ANDROID
