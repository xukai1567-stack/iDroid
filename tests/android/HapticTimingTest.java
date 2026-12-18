// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.os.SystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Device test for HapticLink's Handler queue. Run with app_process and the panel classes. */
public final class HapticTimingTest implements HapticDetector.Sink {
    private final CountDownLatch ended = new CountDownLatch(1);
    private long start, end;
    private int updates;

    @Override public void tap(float strength, float hz) {
        throw new AssertionError("unexpected tap");
    }

    @Override public void sustain(float strength, float hz) {
        if (updates++ == 0) start = SystemClock.uptimeMillis();
    }

    @Override public void sustainEnd() {
        end = SystemClock.uptimeMillis();
        ended.countDown();
    }

    public static void main(String[] args) throws InterruptedException {
        CountDownLatch probing = new CountDownLatch(1), ready = new CountDownLatch(1);
        HapticTimingTest abandoned = new HapticTimingTest();
        Thread caller = Thread.currentThread();
        HapticLink.DelayedSink startup = new HapticLink.DelayedSink(() -> {
            if (Thread.currentThread() == caller) throw new AssertionError("probe on caller");
            probing.countDown();
            try { ready.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new AssertionError(e); }
            return abandoned;
        }, () -> 0);
        if (!probing.await(2, TimeUnit.SECONDS)) throw new AssertionError("probe not started");
        startup.sustain(1f, 150f);
        startup.sustainEnd();
        startup.close();
        ready.countDown();
        if (abandoned.ended.await(100, TimeUnit.MILLISECONDS) || abandoned.updates != 0)
            throw new AssertionError("played after close");

        AtomicInteger delay = new AtomicInteger(150);
        HapticTimingTest recording = new HapticTimingTest();
        try (HapticLink.DelayedSink sink = new HapticLink.DelayedSink(() -> recording, delay::get)) {
            sink.sustain(1f, 150f);
            Thread.sleep(40);
            delay.set(0);
            sink.sustain(0.5f, 150f);
            Thread.sleep(40);
            sink.sustainEnd();
            if (!recording.ended.await(2, TimeUnit.SECONDS)) throw new AssertionError("no end");
            long duration = recording.end - recording.start;
            if (recording.updates != 2 || duration < 50)
                throw new AssertionError(recording.updates + " updates, duration " + duration + " ms");
            System.out.println("HapticTimingTest passed: " + duration + " ms");
        }
    }
}
