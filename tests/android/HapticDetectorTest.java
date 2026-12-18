// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

/** The last actuator record may be followed by silence or by the stream going idle. */
public final class HapticDetectorTest implements HapticDetector.Sink {
    private int taps, updates, ends;
    private float strength, pitch;

    @Override public void tap(float strength, float hz) {
        taps++;
        this.strength = strength;
        pitch = hz;
    }

    @Override public void sustain(float strength, float hz) { updates++; }
    @Override public void sustainEnd() { ends++; }

    private static HapticDetectorTest run(int amplitude, int cycles, boolean silence) {
        HapticDetectorTest sink = new HapticDetectorTest();
        HapticDetector detector = new HapticDetector(48000, sink);
        byte[] record = new byte[512]; // one 187.5 Hz cycle
        for (int i = 0; i < 256; i++) {
            int value = (int) (amplitude * Math.sin(2 * Math.PI * i / 256));
            record[2 * i] = (byte) value;
            record[2 * i + 1] = (byte) (value >> 8);
        }
        for (int i = 0; i < cycles; i++) detector.feed(record, record.length);
        if (silence) detector.feed(new byte[1024], 1024);
        detector.end();
        detector.end();
        if (detector.active()) throw new AssertionError();
        return sink;
    }

    public static void main(String[] args) {
        for (int amplitude : new int[]{0, 500, 1100, 12000}) {
            HapticDetectorTest quiet = run(amplitude, 1, true);
            HapticDetectorTest idle = run(amplitude, 1, false);
            int taps = amplitude > 750 ? 1 : 0;
            if (quiet.taps != taps || idle.taps != taps || quiet.strength != idle.strength
                    || quiet.pitch != idle.pitch || idle.updates != 0 || idle.ends != 0)
                throw new AssertionError(amplitude + " silence=" + quiet.taps + " idle=" + idle.taps);
        }
        for (boolean silence : new boolean[]{false, true}) {
            HapticDetectorTest buzz = run(12000, 20, silence);
            if (buzz.taps != 1 || buzz.updates == 0 || buzz.ends != 1) throw new AssertionError();
        }
        System.out.println("HapticDetector OK");
    }
}
