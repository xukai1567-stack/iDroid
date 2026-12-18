// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * Priority-ordered outgoing queue and wire framer for PanelLink.
 *
 * Touch, pointer, key, and orientation events are queued ahead of high-rate motion sensor
 * samples, and TIME packets are emitted strictly in wire order when draining so priority
 * reordering can never misassociate a timestamp with the wrong event.
 */
final class PanelOutbox {
    static final int TIME = 0x4D544449;  // 'IDTM'
    static final int TIME_SIZE = 20;
    static final int MAX_SENSOR_BACKLOG = 8;

    private static final int MAX_SPARE_TOUCHES = 32;

    enum Text {
        NONE, CHORD, KEY;

        int delayFrom(Text previous) {
            if (this == NONE && previous == NONE) return 0;
            // Bound traffic into the Mac's 64 KiB HID queue. WebKit handles
            // normal keys (including Tab and Return) and text input through
            // different paths. Allow for a selection change in either direction.
            return this == CHORD && previous == CHORD ? 28 : 120;
        }
    }

    private static final class Event {
        final boolean hasTime;
        long nanos;
        final byte[] payload;
        final ByteBuffer touch;
        Text text = Text.NONE;

        Event(boolean hasTime, long nanos, byte[] payload) {
            this.hasTime = hasTime;
            this.nanos = nanos;
            this.payload = payload;
            touch = null;
        }

        Event() {
            hasTime = true;
            touch = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
            payload = touch.array();
        }
    }

    private final ArrayDeque<Event> inputQueue = new ArrayDeque<>();
    private final ArrayDeque<Event> sensorQueue = new ArrayDeque<>();
    private final ArrayDeque<Event> spareTouches = new ArrayDeque<>();
    private final ByteBuffer time = ByteBuffer.allocate(TIME_SIZE).order(ByteOrder.LITTLE_ENDIAN).putInt(TIME);
    private long sentTime;
    private int textPending;

    // PanelLink holds queueLock for both enqueue and drain. Only reuse a touch
    // after its bytes have been copied to the writer's independent batch.
    void enqueueTouch(long nanos, int magic, int finger, int phase, float x, float y) {
        Event event = spareTouches.pollFirst();
        if (event == null) event = new Event();
        event.nanos = nanos;
        event.touch.putInt(0, magic).putInt(4, finger).putInt(8, phase).putFloat(12, x).putFloat(16, y);
        inputQueue.addLast(event);
    }

    void enqueueInput(boolean hasTime, long nanos, byte[] payload) {
        inputQueue.addLast(new Event(hasTime, nanos, payload));
    }

    // Keep all of a character (including its Option release) in one batch.
    void enqueueText(byte[] payload, boolean chord) {
        Event event = new Event(false, 0, payload);
        event.text = chord ? Text.CHORD : Text.KEY;
        inputQueue.addLast(event);
        textPending++;
    }

    void cancelText() {
        if (textPending > 0) inputQueue.removeIf(e -> e.text != Text.NONE);
        textPending = 0;
    }

    int textPending() { return textPending; }

    Text nextText() { return hasInput() ? inputQueue.peekFirst().text : Text.NONE; }

    boolean enqueueSensor(long nanos, byte[] payload) {
        if (sensorQueue.size() > MAX_SENSOR_BACKLOG) return false;
        sensorQueue.addLast(new Event(true, nanos, payload));
        return true;
    }

    boolean isEmpty() {
        return !hasInput() && sensorQueue.isEmpty();
    }

    boolean hasInput() { return !inputQueue.isEmpty(); }

    void reset() {
        inputQueue.clear();
        sensorQueue.clear();
        sentTime = 0;
        textPending = 0;
    }

    /**
     * Drains one priority-ordered batch (input before sensors) into `batch`, framing any
     * required TIME packets in the exact order events will be written to the socket.
     *
     * A timed motion sample needs 68 bytes. A Mac Unicode character can need 360.
     */
    int drainBatch(byte[] batch) {
        ArrayDeque<Event> q = hasInput() ? inputQueue : sensorQueue;
        int len = 0;
        while (!q.isEmpty()) {
            Event next = q.peekFirst();
            if (len > 0 && next.text != Text.NONE) break;
            boolean emitTime = next.hasTime && next.nanos != sentTime;
            int need = (emitTime ? TIME_SIZE : 0) + next.payload.length;
            if (len > 0 && len + need > batch.length) break;
            if (need > batch.length) {
                throw new IllegalArgumentException("batch buffer too small: " + batch.length + " < " + need);
            }
            q.pollFirst();
            if (next.text != Text.NONE) textPending--;
            if (emitTime) {
                time.putLong(4, next.nanos);
                System.arraycopy(time.array(), 0, batch, len, TIME_SIZE);
                len += TIME_SIZE;
                sentTime = next.nanos;
            }
            System.arraycopy(next.payload, 0, batch, len, next.payload.length);
            len += next.payload.length;
            // WebKit forwards key events to the web process asynchronously.
            // Finish this chord before any following character or shortcut.
            if (next.text != Text.NONE) break;
            if (next.touch != null && spareTouches.size() < MAX_SPARE_TOUCHES) spareTouches.addFirst(next);
        }
        return len;
    }
}
