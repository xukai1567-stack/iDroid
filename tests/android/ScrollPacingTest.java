// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

public final class ScrollPacingTest {
    public static void main(String[] args) {
        for (int hz : new int[]{90, 120, 144}) {
            if (ScrollPacing.dragWaitNanos(hz, hz) != Math.round(1e9 / hz)) throw new AssertionError(hz);
        }
        if (ScrollPacing.dragWaitNanos(120, 119.88f) != Math.round(1e9 / 119.88f)) throw new AssertionError();
        for (float hz : new float[]{0, 60, 90, 119, 144, Float.NaN}) {
            if (ScrollPacing.dragWaitNanos(120, hz) != 0) throw new AssertionError(hz);
        }
        if (ScrollPacing.dragWaitNanos(60, 60) != 0 || ScrollPacing.dragWaitNanos(144, 120) != 0)
            throw new AssertionError();

        ScrollPacing s = new ScrollPacing();
        s.down(20, 50, 10);
        if (s.move(26, 58, 100) || s.fling(26, 58, 110, 200, 100)) throw new AssertionError("slop");
        if (!s.move(29, 59, 120) || !s.move(20, 50, 130)) throw new AssertionError("reversal");
        if (s.fling(20, 50, 132, 200, 100)) throw new AssertionError("lift at start");
        s.down(55, 10, 6);
        if (s.fling(70, 10, 133, 200, 100) || s.move(54, 10, 138)) throw new AssertionError("new touch");
        if (!s.move(10, 10, 150) || !s.fling(10, 10, 190, 100, 100)) throw new AssertionError("fling");
        if (s.fling(10, 10, 191, 200, 100) || s.fling(10, 10, 160, 99, 100))
            throw new AssertionError("paused or slow lift");
    }
}
