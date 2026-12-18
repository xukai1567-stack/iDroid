// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * OPPO's, OnePlus's and realme's own effects (com.oplus.os.LinearmotorVibrator), the clicks of
 * their system: waveforms made for the motor, which take a strength. Such a device can report
 * to Android's public interface a motor with neither primitives nor amplitude, and plays its
 * predefined effects at a fraction of the motor's force. Measured with the accelerometer of a
 * PKT110 (m/s², in the hand): this click 2.0, EFFECT_CLICK 0.5, EFFECT_HEAVY_CLICK 0.8.
 *
 * Not a public interface: found by name (those of the PKT110's framework, ColorOS on Android
 * 17), and where anything of it is missing the device is not one of these. Should a call fail
 * all the same, Android's own effects play from then on.
 */
final class LinearMotorHaptics extends Haptics {
    private static final int CLICK = 1;  // EFFECT_WEAK_SHORT_VIBRATE_ONCE: over in 8 ms
    private static final int WEAKEST = 800, STRONGEST = 2400;  // its force is in proportion between the two

    private final Object motor;
    private final Constructor<?> builder;
    private final Method type, strength, setting, async, build, vibrate;
    private boolean failed;

    /** Null where the device has no such motor. */
    static LinearMotorHaptics create(Context c) {
        try {
            // The service is there with other motors too, which have none of these effects.
            Class<?> features = Class.forName("com.oplus.content.OplusFeatureConfigManager");
            Object manager = features.getMethod("getInstance").invoke(null);
            if (!Boolean.TRUE.equals(features.getMethod("hasFeature", String.class)
                    .invoke(manager, "oplus.software.vibrator_lmvibrator"))) return null;
            return new LinearMotorHaptics(c);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private LinearMotorHaptics(Context c) throws ReflectiveOperationException {
        super(c);
        motor = c.getSystemService("linearmotor");
        if (motor == null) throw new ReflectiveOperationException("no linear motor");
        Class<?> effect = Class.forName("com.oplus.os.WaveformEffect");
        Class<?> b = Class.forName("com.oplus.os.WaveformEffect$Builder");
        builder = b.getConstructor();
        type = b.getMethod("setEffectType", int.class);
        strength = b.getMethod("setEffectStrength", int.class);
        setting = b.getMethod("setStrengthSettingEnabled", boolean.class);
        async = b.getMethod("setAsynchronous", boolean.class);
        build = b.getMethod("build");
        vibrate = motor.getClass().getMethod("vibrate", effect);
    }

    /** Most of iOS's taps are of 0.4 to 0.9 and clear ones on a phone: the motor's upper half. */
    private static int strength(float s) {
        return Math.round(Math.max(WEAKEST, Math.min(STRONGEST, Math.min(800 + 4000 * s, 1250 + 1250 * s))));
    }

    @Override
    public void tap(float s, float hz) {
        if (failed) {
            super.tap(s, hz);
            return;
        }
        try {
            Object b = builder.newInstance();
            type.invoke(b, CLICK);
            strength.invoke(b, strength(s));
            setting.invoke(b, false);  // this strength, not the one of Android's touch feedback
            async.invoke(b, true);
            vibrate.invoke(motor, build.invoke(b));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, "linear motor", e);
            failed = true;
            super.tap(s, hz);
        }
    }
}
