// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * Remaps Android sensor vectors and attitude quaternions from the device's natural sensor
 * frame (Surface.ROTATION_0) into the current display's coordinate frame (x right, y up,
 * z out of the screen).
 *
 * On portrait-natural phones where the activity stays at ROTATION_0 this is the identity.
 * On landscape-natural tablets and foldable inner displays (e.g. Galaxy Z Fold8, #1108),
 * portrait display mode sits at ROTATION_90 or ROTATION_270 relative to the hardware sensor
 * axes; without remapping, gravity points along x instead of y and iOS/iPadOS rotates 90°.
 */
final class MotionAxes {
    static final int ROTATION_0 = 0, ROTATION_90 = 1, ROTATION_180 = 2, ROTATION_270 = 3;
    private static final float INV_SQRT2 = 0.70710678f;

    // Where gravity is in the screen's plane for portrait, upside down, landscape left, right.
    private static final double[] ANGLES = {0, 0, 180, -90, 90};

    private MotionAxes() { }

    static int portraitRotation(int physicalWidth, int physicalHeight) {
        return physicalWidth > physicalHeight ? ROTATION_270 : ROTATION_0;
    }

    /** Screen-frame X component from natural sensor (x, y) at `rotation` (Surface.ROTATION_*). */
    static float remapX(int rotation, float x, float y) {
        switch (rotation) {
            case ROTATION_90:  return -y;
            case ROTATION_180: return -x;
            case ROTATION_270: return y;
            default:           return x;
        }
    }

    /** Screen-frame Y component from natural sensor (x, y) at `rotation` (Surface.ROTATION_*). */
    static float remapY(int rotation, float x, float y) {
        switch (rotation) {
            case ROTATION_90:  return x;
            case ROTATION_180: return -y;
            case ROTATION_270: return -x;
            default:           return y;
        }
    }

    /**
     * Remaps a unit attitude quaternion `q` (Android's [w, x, y, z] order, mapping natural
     * device vectors into world space) into screen-frame attitude `out` ([x, y, z, w] order,
     * as CoreMotion's CMQuaternion carries it): R_screen = R_device * R_z(-rotation).
     */
    static void remapQuaternion(int rotation, float[] q, float[] out) {
        float w = q[0], x = q[1], y = q[2], z = q[3];
        switch (rotation) {
            case ROTATION_90:  // right-multiply by q_z(-90°) = (c, 0, 0, -c)
                out[0] = (x - y) * INV_SQRT2;
                out[1] = (y + x) * INV_SQRT2;
                out[2] = (z - w) * INV_SQRT2;
                out[3] = (w + z) * INV_SQRT2;
                break;
            case ROTATION_180:  // right-multiply by q_z(180°) = (0, 0, 0, 1)
                out[0] = y;
                out[1] = -x;
                out[2] = w;
                out[3] = -z;
                break;
            case ROTATION_270:  // right-multiply by q_z(+90°) = (c, 0, 0, +c)
                out[0] = (x + y) * INV_SQRT2;
                out[1] = (y - x) * INV_SQRT2;
                out[2] = (z + w) * INV_SQRT2;
                out[3] = (w - z) * INV_SQRT2;
                break;
            default:
                out[0] = x;
                out[1] = y;
                out[2] = z;
                out[3] = w;
                break;
        }
    }

    /**
     * UIDeviceOrientation (1 portrait, 2 upside down, 3 landscape left, 4 landscape right,
     * 5 face up, 6 face down) from Android's accelerometer reading `v` (m/s²) and the
     * display's current `rotation`, with 60° hysteresis from `held`.
     */
    static int fromGravity(float[] v, float gEarth, int rotation, int held) {
        float sx = remapX(rotation, v[0], v[1]);
        float sy = remapY(rotation, v[0], v[1]);
        // iOS's acceleration, in g: gravity reads -1 along the way down.
        float x = -sx / gEarth, y = -sy / gEarth, z = -v[2] / gEarth;
        float g = (float) Math.sqrt(x * x + y * y + z * z);
        if (g < 0.8f || g > 1.2f) return held;  // moving, not held still
        int now = held;
        if (Math.hypot(x, y) > 0.5f * g) {
            // Gravity's angle in the screen's plane: 0 portrait, 90 landscape to the right.
            double angle = Math.toDegrees(Math.atan2(x, -y));
            if (held < 1 || held > 4 || distance(angle, ANGLES[held]) > 60) {
                now = 1;
                for (int o = 2; o <= 4; ++o)
                    if (distance(angle, ANGLES[o]) < distance(angle, ANGLES[now])) now = o;
            }
        } else if (Math.abs(z) > 0.9f * g) {
            now = z < 0 ? 5 : 6;
        }
        return now;
    }

    private static double distance(double a, double b) {
        double d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }
}
