// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * Finds the events in an actuator's waveform. iOS's synthesizer renders a tap as a cycle or
 * a few of a sine, at the pitch its sharpness asks for (80 to 300 Hz on this phone), and a
 * longer vibration as one that goes on, with exact silence between. A tap is told at the end
 * of its first half-wave, 2 to 8 ms in, which has both its strength and its pitch: waiting
 * for its end would be felt. What goes on and does not die away as a tap's ringing does is a
 * vibration, told as it starts, whenever its strength changes, every AGAIN_MS at the least,
 * and as it ends.
 */
final class HapticDetector {
    interface Sink {
        /** A tap: its strength, 0..1, and its pitch in Hz. */
        void tap(float strength, float hz);

        /** A vibration starts, or goes on with this strength: told again within AGAIN_MS, until its end. */
        void sustain(float strength, float hz);

        /** The vibration is over. */
        void sustainEnd();
    }

    /** The longest a sink has no word of a vibration that goes on. */
    static final int AGAIN_MS = 1000;

    private static final int FLOOR = 250;          // of 32768: below, silence
    private static final float FULL = 24000;       // a tap of intensity 1
    private static final int FAINT = 1500;         // a first half-wave below may only lead in to the tap
    private static final int LEAD_MS = 12;         // for this long
    private static final int RATTLE_MS = 4;        // a click of fast swings (the time picker's) has had its top
    private static final int QUIET_MS = 8;         // silence that ends an event
    private static final int STEADY_MS = 24;       // a tap has lost much of its strength by then
    private static final int ATTACK_MS = 15;       // between two taps' starts, at least
    private static final int UPDATE_MS = 30;       // between two strengths of a vibration
    private static final float STEADY = 0.7f;      // of its highest in UPDATE_MS: less, and it is dying away
    private static final int SWING_MS = 2;         // without a sample above the floor: between two half-waves
    private static final float LOWEST_HZ = 60, HIGHEST_HZ = 400;

    private final Sink sink;
    private final int rate;
    private long now;            // samples so far
    private long started = -1;   // the event's first sample; -1: none
    private long lastLoud;       // the last sample above the floor
    private long lastTap;        // when the last tap of this event began
    private long lobeStart, lobeTop;  // the half-wave under way, and where it is highest
    private int lobePeak, lobeSign;
    private int previousPeak;    // the half-wave before
    private int tapPeak;         // the first of the last tap
    private boolean sustained;
    private int windowPeak;      // since the last strength told
    private long windowStart, toldAt;
    private float told, pitch;

    HapticDetector(int rate, Sink sink) {
        this.rate = rate;
        this.sink = sink;
    }

    /** 16-bit little-endian samples, in the first `length` bytes. */
    void feed(byte[] pcm, int length) {
        for (int i = 0; i + 1 < length; i += 2) sample((short) (pcm[i] & 0xff | pcm[i + 1] << 8));
    }

    /** An event is under way: silence is still to end it. */
    boolean active() { return started >= 0; }

    /** No more samples come, and none said that the event is over. */
    void end() {
        if (started < 0) return;
        // A faint first cycle may still be waiting for a stronger one when records stop.
        if (tapPeak == 0 && previousPeak > FAINT / 2) tap(previousPeak, pitch);
        if (sustained) sink.sustainEnd();
        started = -1;
    }

    private long ms(int n) { return (long) n * rate / 1000; }

    private void sample(int v) {
        long t = now++;
        int level = Math.abs(v);
        if (level >= FLOOR) lastLoud = t;
        if (started < 0) {
            if (level < FLOOR) return;
            started = lobeStart = lastTap = windowStart = t;
            lobePeak = previousPeak = tapPeak = windowPeak = 0;
            lobeSign = v < 0 ? -1 : 1;
            sustained = false;
            pitch = 0;
        } else if (t - lastLoud > ms(QUIET_MS)) {
            end();
            return;
        }
        if (tapPeak == 0 && previousPeak >= FAINT && t - started >= ms(RATTLE_MS)) tap(previousPeak, pitch);
        int sign = level < FLOOR ? 0 : v < 0 ? -1 : 1;
        if (sign != lobeSign && lobeSign != 0) endLobe(t);
        if (sign != lobeSign) {
            lobeSign = sign;
            lobeStart = t;
            lobePeak = 0;
        }
        if (level > lobePeak) {
            lobePeak = level;
            lobeTop = t;
        }
        windowPeak = Math.max(windowPeak, level);
        if (tapPeak != 0 && t - windowStart >= ms(UPDATE_MS)) {
            int latest = Math.max(previousPeak, lobePeak);
            if (sustained) {
                sustain(t, windowPeak);
            } else if (t - lastLoud <= ms(SWING_MS) && latest >= STEADY * windowPeak) {
                sustain(t, latest);
            } else {
                windowPeak = 0;
                windowStart = t;
            }
        }
    }

    private void tap(int peak, float hz) {
        sink.tap(Math.min(1, peak / FULL), hz);
        lastTap = lobeStart;
        tapPeak = peak;
        windowPeak = 0;  // what follows is judged without it
        windowStart = now;
    }

    private void sustain(long t, int peak) {
        float strength = Math.min(1, peak / FULL);
        if (!sustained || Math.abs(strength - told) > 0.08f || t - toldAt >= ms(AGAIN_MS)) {
            sink.sustain(strength, pitch);
            told = strength;
            toldAt = t;
        }
        sustained = true;
        windowPeak = 0;
        windowStart = t;
    }

    /** A half-wave is over: the first of an event that is not faint is a tap, and so is one that jumps out of it. */
    private void endLobe(long t) {
        // From its top down: the way up is the attack's too, and longer.
        float hz = Math.max(LOWEST_HZ, Math.min(HIGHEST_HZ, rate / 4f / Math.max(1, t - lobeTop)));
        pitch = pitch == 0 ? hz : pitch + (hz - pitch) / 8;
        boolean first = tapPeak == 0;
        int highest = first ? Math.max(lobePeak, previousPeak) : lobePeak;
        if (first && (highest < FAINT && t - started < ms(LEAD_MS)
                || hz >= HIGHEST_HZ && t - started < ms(RATTLE_MS))) {
            previousPeak = highest;
            return;
        }
        if (first || t - lastTap >= ms(ATTACK_MS) && lobePeak > 2 * previousPeak && !sustained) {
            tap(highest, hz);
        } else if (!sustained && t - lastTap >= ms(STEADY_MS) && lobePeak >= 0.75f * Math.max(tapPeak, previousPeak)) {
            sustain(t, lobePeak);
        }
        previousPeak = lobePeak;
    }
}
