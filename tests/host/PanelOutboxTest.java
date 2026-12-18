// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Regression tests for PanelOutbox priority ordering and wire-order TIME framing. */
public final class PanelOutboxTest {
    private static final int TOUCH = 0x43544449;         // 'IDTC'
    private static final int POINTER = 0x54504449;       // 'IDPT'
    private static final int KEY = 0x594B4449;           // 'IDKY'
    private static final int SENSOR = 0x4E534449;        // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449; // 'IDDM'

    private static byte[] pkt20(int magic, int a, int b, float x, float y) {
        return ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(magic).putInt(a).putInt(b).putFloat(x).putFloat(y).array();
    }

    private static byte[] dm48() {
        ByteBuffer b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION);
        for (int i = 0; i < 10; i++) b.putFloat(i * 0.1f);
        return b.putInt(0).array();
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        PanelOutbox out = new PanelOutbox();
        byte[] buf = new byte[1024];

        // 1. Sensor(T=100) queued before multi-touch(T=100, f0 + f1):
        //    Touches drain first, MUST emit TIME(100) once, and second finger deduplicates TIME.
        out.enqueueSensor(100L, pkt20(SENSOR, 1, 0, 1f, 2f));
        out.enqueueInput(true, 100L, pkt20(TOUCH, 0, 0, 10f, 20f));
        out.enqueueInput(true, 100L, pkt20(TOUCH, 1, 0, 30f, 40f));

        int n1 = out.drainBatch(buf);
        check(n1 == 60, "expected 60 bytes for input batch, got " + n1);
        ByteBuffer r1 = ByteBuffer.wrap(buf, 0, n1).order(ByteOrder.LITTLE_ENDIAN);
        check(r1.getInt() == PanelOutbox.TIME && r1.getLong() == 100L, "first packet must be TIME(100)");
        r1.getLong();
        check(r1.getInt() == TOUCH && r1.getInt() == 0 && r1.getInt() == 0, "second packet must be TOUCH f0 DOWN");
        r1.getFloat(); r1.getFloat();
        check(r1.getInt() == TOUCH && r1.getInt() == 1 && r1.getInt() == 0, "third packet must be TOUCH f1 DOWN");

        // Next drain pops sensor(T=100); wire sentTime is already 100, so no duplicate TIME.
        int n2 = out.drainBatch(buf);
        check(n2 == 20, "expected 20 bytes for sensor at same timestamp, got " + n2);
        ByteBuffer r2 = ByteBuffer.wrap(buf, 0, n2).order(ByteOrder.LITTLE_ENDIAN);
        check(r2.getInt() == SENSOR, "expected SENSOR packet");

        // 2. Sensor(T=200) queued before touch(T=205) then deviceMotion(T=205):
        //    Touch(205) goes out first with TIME(205); sensor(200) and deviceMotion(205)
        //    each carry their own TIME packets on the wire so timestamps never misassociate.
        out.enqueueSensor(200L, pkt20(SENSOR, 1, 0, 0f, 0f));
        out.enqueueInput(true, 205L, pkt20(TOUCH, 0, 1, 12f, 22f));
        out.enqueueSensor(205L, dm48());

        int n3 = out.drainBatch(buf);
        check(n3 == 40, "expected TIME(205)+TOUCH(205) = 40 bytes, got " + n3);
        ByteBuffer r3 = ByteBuffer.wrap(buf, 0, n3).order(ByteOrder.LITTLE_ENDIAN);
        check(r3.getInt() == PanelOutbox.TIME && r3.getLong() == 205L, "touch must emit TIME(205)");

        int n4 = out.drainBatch(buf);
        check(n4 == 108, "expected 108 bytes for two sensors with distinct timestamps, got " + n4);
        ByteBuffer r4 = ByteBuffer.wrap(buf, 0, n4).order(ByteOrder.LITTLE_ENDIAN);
        check(r4.getInt() == PanelOutbox.TIME && r4.getLong() == 200L, "sensor1 must emit TIME(200)");
        r4.getLong();
        check(r4.getInt() == SENSOR, "sensor1 payload");
        r4.position(r4.position() + 16);
        check(r4.getInt() == PanelOutbox.TIME && r4.getLong() == 205L, "sensor2 must emit TIME(205)");
        r4.getLong();
        check(r4.getInt() == DEVICE_MOTION, "sensor2 payload");

        // 3. Non-timestamped KEY does not clobber sentTime; POINTER(205) reuses 205.
        out.enqueueInput(false, 0L, pkt20(KEY, 0x07, 4, 1, 0));
        out.enqueueInput(true, 205L, pkt20(POINTER, 1, 0, 5f, 6f));
        int n5 = out.drainBatch(buf);
        check(n5 == 40, "expected KEY+POINTER without extra TIME, got " + n5);

        // 4. Reconnect resets sentTime to 0 so T=205 re-emits TIME(205).
        out.reset();
        check(out.isEmpty(), "reset must clear queues");
        out.enqueueInput(true, 205L, pkt20(TOUCH, 0, 2, 12f, 22f));
        int n6 = out.drainBatch(buf);
        check(n6 == 40, "expected TIME(205)+TOUCH after reset, got " + n6);
        ByteBuffer r6 = ByteBuffer.wrap(buf, 0, n6).order(ByteOrder.LITTLE_ENDIAN);
        check(r6.getInt() == PanelOutbox.TIME && r6.getLong() == 205L, "reconnect must re-emit TIME(205)");

        // 5. Explicit nanos=0 after non-zero timestamp emits TIME(0) ("now").
        out.enqueueInput(true, 0L, pkt20(TOUCH, 0, 3, 0f, 0f));
        int n7 = out.drainBatch(buf);
        check(n7 == 40, "expected TIME(0)+TOUCH after non-zero time, got " + n7);
        ByteBuffer r7 = ByteBuffer.wrap(buf, 0, n7).order(ByteOrder.LITTLE_ENDIAN);
        check(r7.getInt() == PanelOutbox.TIME && r7.getLong() == 0L, "must emit TIME(0)");

        // 6. Sensor backpressure caps buffered samples without affecting input queue.
        int accepted = 0;
        for (int i = 0; i < 20; i++) {
            if (out.enqueueSensor(300L + i, pkt20(SENSOR, 1, 0, i, 0))) accepted++;
        }
        check(accepted == PanelOutbox.MAX_SENSOR_BACKLOG + 1, "expected 9 buffered sensor samples, got " + accepted);

        // 7. Batch splitting when buffer fills mid-queue preserves all events and timestamps.
        byte[] small = new byte[80];
        int totalEvents = 0;
        while (!out.isEmpty()) {
            int n = out.drainBatch(small);
            check(n > 0 && n <= small.length, "invalid small batch size " + n);
            totalEvents += n / 40;
        }
        check(totalEvents == accepted, "expected all " + accepted + " sensor events drained, got " + totalEvents);

        // Long commits should never split Option down/up or drop unrelated physical keys.
        out.enqueueInput(false, 0, pkt20(KEY, 7, 227, 0, 0));
        out.enqueueText(new byte[200], true);
        out.enqueueText(new byte[40], false);
        out.enqueueText(new byte[360], true);
        out.enqueueInput(false, 0, pkt20(KEY, 7, 4, 0, 0));
        check(out.nextText() == PanelOutbox.Text.NONE && out.drainBatch(buf) == 20
                        && out.nextText() == PanelOutbox.Text.CHORD,
                "separate a selection shortcut from its replacement");
        PanelOutbox.Text chord = out.nextText();
        check(out.drainBatch(buf) == 200 && out.nextText() == PanelOutbox.Text.KEY, "isolate Return");
        PanelOutbox.Text enter = out.nextText();
        check(enter.delayFrom(chord) > chord.delayFrom(chord) && chord.delayFrom(enter) > chord.delayFrom(chord),
                "pace the input source change on either side of Return");
        check(out.drainBatch(buf) == 40 && out.nextText() == chord, "resume normal chord pacing");
        check(out.textPending() == 1, "one character left");
        out.cancelText();
        check(out.textPending() == 0 && out.nextText() == PanelOutbox.Text.NONE && out.drainBatch(buf) == 20,
                "keep hardware key-up on cancellation");
        out.enqueueText(new byte[360], true);
        out.reset();
        check(out.textPending() == 0 && out.isEmpty(), "reconnect clears text");

        // Compare the reusable path byte for byte against independently packed
        // events, including history, equal timestamps, trackpad and reconnect.
        PanelOutbox reference = new PanelOutbox();
        byte[] expected = new byte[100];
        byte[] actual = new byte[100];
        for (int round = 0; round < 4; ++round) {
            for (int i = 0; i < 64; ++i) {
                long at = 10000000000L + i / 2;
                int kind = (round & 1) == 0 ? TOUCH : 0x50544449;
                int phase = i < 2 ? 0 : i < 62 ? 1 : 2;
                float x = i / 64f, y = 1f - x;
                reference.enqueueInput(true, at, pkt20(kind, i % 2, phase, x, y));
                out.enqueueTouch(at, kind, i % 2, phase, x, y);
            }
            while (!reference.isEmpty()) {
                int count = reference.drainBatch(expected);
                check(out.drainBatch(actual) == count, "touch batch length");
                for (int i = 0; i < count; i++) check(actual[i] == expected[i], "touch batch bytes");
            }
            check(out.isEmpty(), "touch count");
            out.enqueueTouch(55, TOUCH, 0, 3, 0, 0);
            out.reset();
            reference.reset();
        }
        System.out.println("PanelOutboxTest: passed");
    }
}
