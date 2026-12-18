// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * Host JVM unit tests for MotionAxes display-rotation remapping (vectors, quaternions,
 * and gravity-derived UIDeviceOrientation).
 */
public final class MotionAxesTest {
    private static final float G = 9.80665f;
    private static final float S2 = (float) Math.sqrt(0.5);
    private static int failures;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            System.err.println("FAIL: " + msg);
            failures++;
        } else {
            System.out.println("ok " + msg);
        }
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 1e-5f;
    }

    private static void testVectorRemap() {
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_0, 2, 3), 2) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_0, 2, 3), 3),
              "ROTATION_0 is identity");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_90, 2, 3), -3) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_90, 2, 3), 2),
              "ROTATION_90 maps natural (+x, +y) to screen (+y, -x)");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_180, 2, 3), -2) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_180, 2, 3), -3),
              "ROTATION_180 negates both screen axes");
        check(near(MotionAxes.remapX(MotionAxes.ROTATION_270, 2, 3), 3) &&
              near(MotionAxes.remapY(MotionAxes.ROTATION_270, 2, 3), -2),
              "ROTATION_270 maps natural (+x, +y) to screen (-y, +x)");
    }

    private static void testFoldablePortraitAndLandscapeGravity() {
        // Portrait-natural phone (ROTATION_0): gravity up along +y is portrait (1),
        // +x is landscape left (3), -x is landscape right (4), -y is upside down (2).
        check(MotionAxes.fromGravity(new float[]{0, G, 0}, G, MotionAxes.ROTATION_0, 0) == 1,
              "ROTATION_0 +Y gravity is portrait (1)");
        check(MotionAxes.fromGravity(new float[]{0, -G, 0}, G, MotionAxes.ROTATION_0, 0) == 2,
              "ROTATION_0 -Y gravity is upside down (2)");
        check(MotionAxes.fromGravity(new float[]{G, 0, 0}, G, MotionAxes.ROTATION_0, 0) == 3,
              "ROTATION_0 +X gravity is landscape left (3)");
        check(MotionAxes.fromGravity(new float[]{-G, 0, 0}, G, MotionAxes.ROTATION_0, 0) == 4,
              "ROTATION_0 -X gravity is landscape right (4)");

        // Landscape-natural foldable/tablet held upright in Android portrait (ROTATION_90):
        // natural +X points up along the portrait display, so accelerometer reads (+G, 0, 0).
        check(MotionAxes.fromGravity(new float[]{G, 0, 0}, G, MotionAxes.ROTATION_90, 0) == 1,
              "ROTATION_90 +X gravity (upright portrait on landscape-natural display) is portrait (1)");
        // Same display rotated to ROTATION_270: natural -X points up -> (-G, 0, 0) is portrait (1).
        check(MotionAxes.fromGravity(new float[]{-G, 0, 0}, G, MotionAxes.ROTATION_270, 0) == 1,
              "ROTATION_270 -X gravity is portrait (1)");
        // Turned 90° sideways while display stays locked at ROTATION_90: natural -Y points up -> landscape left (3).
        check(MotionAxes.fromGravity(new float[]{0, -G, 0}, G, MotionAxes.ROTATION_90, 0) == 3,
              "ROTATION_90 -Y gravity is landscape left (3)");
        // Face up / face down are unaffected by display rotation around Z.
        check(MotionAxes.fromGravity(new float[]{0, 0, G}, G, MotionAxes.ROTATION_90, 0) == 5,
              "ROTATION_90 +Z gravity stays face up (5)");
        check(MotionAxes.fromGravity(new float[]{0, 0, -G}, G, MotionAxes.ROTATION_270, 0) == 6,
              "ROTATION_270 -Z gravity stays face down (6)");
        // Hysteresis holds current portrait within 60° tilt on a rotated display.
        float tilt = (float) Math.toRadians(50);
        check(MotionAxes.fromGravity(new float[]{G * (float) Math.cos(tilt), G * (float) Math.sin(tilt), 0},
                G, MotionAxes.ROTATION_90, 1) == 1,
              "ROTATION_90 preserves 60-degree hysteresis");
    }

    private static void testFoldingDisplay() {
        // Same natural sample before, during and after switching to a landscape panel.
        float[] q = {S2, 0, 0, -S2}, out = new float[4];
        for (int width : new int[]{1080, 2400, 1080}) {
            int rot = MotionAxes.portraitRotation(width, 1800);
            MotionAxes.remapQuaternion(rot, q, out);
            float x = MotionAxes.remapX(rot, -G, 0), y = MotionAxes.remapY(rot, -G, 0);
            boolean inner = width == 2400;
            check(near(x, inner ? 0 : -G) && near(y, inner ? G : 0) &&
                  near(out[2], inner ? 0 : -S2) && near(out[3], inner ? 1 : S2),
                  "portrait vectors and attitude for physical width " + width);
        }
    }

    private static void testQuaternionRemap() {
        float[] out = new float[10];
        // Device rotated +90° CCW in world space -> q_dev = (cos 45°, 0, 0, +sin 45°).
        // At ROTATION_90 the screen aligns with world, so screen attitude must be identity (0, 0, 0, 1).
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_90, new float[]{S2, 0, 0, S2}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_90 cancels +90° Z natural attitude to identity");

        // Device rotated -90° CW in world space -> q_dev = (cos 45°, 0, 0, -sin 45°).
        // At ROTATION_270 the screen aligns with world -> identity.
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_270, new float[]{S2, 0, 0, -S2}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_270 cancels -90° Z natural attitude to identity");

        // Device rotated 180° in world space -> q_dev = (0, 0, 0, 1).
        // At ROTATION_180 the screen aligns with world -> identity (sign +/-1).
        MotionAxes.remapQuaternion(MotionAxes.ROTATION_180, new float[]{0, 0, 0, 1}, out);
        check(near(out[0], 0) && near(out[1], 0) && near(out[2], 0) && near(Math.abs(out[3]), 1),
              "ROTATION_180 cancels 180° Z natural attitude to identity");

        // Mixed-axis attitude verification: pitch +90° around natural X -> q_dev = (c, c, 0, 0),
        // which maps natural (+X, +Y, +Z) -> world (+X, +Z, -Y).
        // For every display rotation, rotating screen basis vectors e_x, e_y, e_z by q_screen
        // must match rotating their natural counterparts by q_dev:
        //   ROTATION_90:  screen +X = nat -Y -> -Z_w; screen +Y = nat +X -> +X_w; screen +Z = nat +Z -> -Y_w
        //   ROTATION_180: screen +X = nat -X -> -X_w; screen +Y = nat -Y -> -Z_w; screen +Z = nat +Z -> -Y_w
        //   ROTATION_270: screen +X = nat +Y -> +Z_w; screen +Y = nat -X -> -X_w; screen +Z = nat +Z -> -Y_w
        float[] pitchX90 = {S2, S2, 0, 0};
        checkScreenBasis(MotionAxes.ROTATION_0,   pitchX90,  1,  0,  0,   0,  0,  1,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_90,  pitchX90,  0,  0, -1,   1,  0,  0,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_180, pitchX90, -1,  0,  0,   0,  0, -1,   0, -1,  0);
        checkScreenBasis(MotionAxes.ROTATION_270, pitchX90,  0,  0,  1,  -1,  0,  0,   0, -1,  0);

        // Arbitrary unit quaternion preserves unit norm across every rotation.
        float[] q = {0.5f, 0.5f, 0.5f, 0.5f};
        for (int rot = 0; rot <= 3; ++rot) {
            MotionAxes.remapQuaternion(rot, q, out);
            float norm2 = out[0] * out[0] + out[1] * out[1] + out[2] * out[2] + out[3] * out[3];
            check(near(norm2, 1f), "rotation " + rot + " preserves quaternion unit norm");
        }
    }

    private static void checkScreenBasis(
            int rot, float[] qDev,
            float ex0, float ex1, float ex2,
            float ey0, float ey1, float ey2,
            float ez0, float ez1, float ez2) {
        float[] out = new float[10];
        MotionAxes.remapQuaternion(rot, qDev, out);
        float x = out[0], y = out[1], z = out[2], w = out[3];
        // Columns of rotation matrix R(q) = images of screen basis e_x, e_y, e_z in world space.
        float rx0 = 1 - 2 * (y * y + z * z), rx1 = 2 * (x * y + w * z), rx2 = 2 * (x * z - w * y);
        float ry0 = 2 * (x * y - w * z),     ry1 = 1 - 2 * (x * x + z * z), ry2 = 2 * (y * z + w * x);
        float rz0 = 2 * (x * z + w * y),     rz1 = 2 * (y * z - w * x),     rz2 = 1 - 2 * (x * x + y * y);
        check(near(rx0, ex0) && near(rx1, ex1) && near(rx2, ex2) &&
              near(ry0, ey0) && near(ry1, ey1) && near(ry2, ey2) &&
              near(rz0, ez0) && near(rz1, ez1) && near(rz2, ez2),
              "mixed-axis pitchX90 rotation " + rot + " maps screen basis to expected world axes");
    }

    public static void main(String[] args) {
        testVectorRemap();
        testFoldablePortraitAndLandscapeGravity();
        testFoldingDisplay();
        testQuaternionRemap();
        if (failures > 0) {
            System.err.println(failures + " failed");
            System.exit(1);
        }
        System.out.println("all passed");
    }
}
