// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/** Presentation timing for a single finger. The UI thread owns one per panel. */
final class ScrollPacing {
    // Android 12 and 13 keep the last MOVE's velocity on UP. Apply the velocity
    // tracker's stopped-pointer timeout at lift and when renewing a drag.
    static final long STOPPED_MS = 40;

    private float startX, startY;
    private int slop;
    private long lastMoveAt;
    private boolean dragging;

    void down(float x, float y, int touchSlop) {
        startX = x;
        startY = y;
        slop = touchSlop;
        lastMoveAt = -1;
        dragging = false;
    }

    boolean move(float x, float y, long at) {
        lastMoveAt = at;
        // Keep pacing when a drag reverses and crosses its starting point.
        if (!dragging) dragging = Math.hypot(x - startX, y - startY) > slop;
        return dragging;
    }

    boolean fling(float x, float y, long at, double speed, int minimumSpeed) {
        return lastMoveAt >= 0 && at - lastMoveAt <= STOPPED_MS && speed >= minimumSpeed
                && Math.hypot(x - startX, y - startY) > slop;
    }

    // A faster guest on a slower screen must be able to replace queued frames.
    static long dragWaitNanos(int guestHz, float screenHz) {
        return guestHz >= 90 && Math.abs(screenHz - guestHz) < 1 ? Math.round(1e9 / screenHz) : 0;
    }
}
