// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * RichTap transient effects, with intensity and frequency, via the vendor's HapticPlayer.
 * Sustained vibration uses Android's public API so it can be cancelled as soon as iOS stops it.
 */
final class RichTapHaptics extends Haptics {
    private static final int HE_1_MIN_MAJOR = 0x16;

    private final Method create, start, stop;
    private final Constructor<?> player;
    private Object tapPlayer;
    private boolean failed;

    /** Null unless the device has a player that supports HE 1. */
    static RichTapHaptics create(Context c) {
        // On duchamp with Android 17 (#2181), HapticPlayer posts to its own worker,
        // where VibratorManagerService throws in HalVibration.canPipelineWith.
        // The exception escapes tap()'s catch. Use Android's public effects there.
        if (Build.VERSION.SDK_INT == 37 && "duchamp".equals(Build.DEVICE)
                && "Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)) return null;
        try {
            return new RichTapHaptics(c);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private RichTapHaptics(Context c) throws ReflectiveOperationException {
        super(c);
        Class<?> effect = Class.forName("android.os.DynamicEffect");
        Class<?> p = Class.forName("android.os.HapticPlayer");
        if (!Boolean.TRUE.equals(p.getMethod("isAvailable").invoke(null)) || !supportsHe1(p))
            throw new ReflectiveOperationException("HE 1 not available");
        create = effect.getMethod("create", String.class);
        player = p.getConstructor(effect);
        start = p.getMethod("start", int.class, int.class, int.class);
        stop = p.getMethod("stop");
    }

    private static boolean supportsHe1(Class<?> player) throws ReflectiveOperationException {
        try {
            // The RichTap reference player rejects HE 1 below engine version 1.6.
            int major = (int) player.getMethod("getMajorVersion").invoke(null);
            return major >= HE_1_MIN_MAJOR && major <= 0xff;
        } catch (NoSuchMethodException e) {
            // Xiaomi's MiHaptic player exposes a string instead. HE 1 was verified on 2.0.
            return "Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)
                    && "2.0".equals(player.getMethod("getVersion").invoke(null));
        }
    }

    /**
     * iOS's 80 to 200 Hz and up, as 40 to 53 of RichTap's 0 to 100: there a transient is both
     * strong and short on the two phones measured. From 60 on a PKT110 has a third of its force,
     * from 80 on a Xiaomi 14 Pro half, and at 20 the latter swings for 19 ms, not 5 to 12.
     */
    private static int frequency(float hz) {
        return Math.round(Math.max(40, Math.min(53, 40 + (hz - 80) * 13 / 120)));
    }

    private Object newPlayer(String event) throws ReflectiveOperationException {
        return player.newInstance(create.invoke(null,
                "{\"Metadata\":{\"Version\":1},\"Pattern\":[{\"Event\":" + event + "}]}"));
    }

    @Override
    public void tap(float strength, float hz) {
        if (failed) {
            super.tap(strength, hz);
            return;
        }
        try {
            tapPlayer = newPlayer(String.format(Locale.ROOT, "{\"Type\":\"transient\",\"RelativeTime\":0,"
                    + "\"Parameters\":{\"Intensity\":%d,\"Frequency\":%d}}",
                    Math.max(1, Math.round(100 * (float) Math.sqrt(strength))), frequency(hz)));
            start.invoke(tapPlayer, 1, 0, 255);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "RichTap tap", e);
            failed = true;
            stopTap();
            super.tap(strength, hz);
        }
    }

    @Override
    public void sustain(float strength, float hz) {
        // The detector can emit a tap at the onset of a sustained waveform.
        stopTap();
        super.sustain(strength, hz);
    }

    private void stopTap() {
        if (tapPlayer == null) return;
        try {
            stop.invoke(tapPlayer);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "RichTap stop tap", e);
            failed = true;
        } finally {
            tapPlayer = null;
        }
    }
}
