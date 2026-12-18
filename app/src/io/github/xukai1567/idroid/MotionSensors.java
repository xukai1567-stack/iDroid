// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

/**
 * This phone's accelerometer, gyroscope and magnetometer as the iPhone's (kernel/hostlink.h):
 * each is on while iOS wants its samples, at the rate it wants them, and its samples go over the
 * panel link in iOS's terms. Android's and iOS's axes are the same (x to the right, y to the top
 * of the screen, z out of it); Android's accelerometer gives the force that holds the phone up in
 * m/s², iOS's the acceleration in g, the other way round. Gyroscope and magnetometer are the
 * uncalibrated ones where the phone has them: CoreMotion's gyro and magnetometer data are the
 * sensors' own, and its device motion takes the bias out itself.
 *
 * What the iPhone's motion coprocessor works out from them comes from Android's sensor fusion:
 * device motion (attitude from the game rotation vector, with the calibrated gyroscope's rotation
 * rate and the linear acceleration) and which way up the phone is held, from gravity.
 */
final class MotionSensors implements SensorEventListener {
    static final int ACCELEROMETER = 1, GYRO = 2, MAGNETOMETER = 3, DEVICE_MOTION = 4, ORIENTATION = 5;
    // 200 Hz: faster needs HIGH_SAMPLING_RATE_SENSORS (Android 12), and iOS asks 100 at most.
    private static final int FASTEST_US = 5000;
    private static final float G = SensorManager.GRAVITY_EARTH;

    private final Context context;
    private final SensorManager manager;
    private final DisplayManager displayManager;
    private final PanelLink link;
    private final Sensor[] sensors = new Sensor[4];
    private final int[] micros = new int[6];  // what each is on at; 0: off
    private final HandlerThread thread = new HandlerThread("motion-sensors");
    private final Handler handler;
    private final DisplayManager.DisplayListener displayListener;
    // Read and written on `handler` only.
    private int cachedPortraitRotation = Surface.ROTATION_0;

    MotionSensors(Context context, PanelLink link) {
        this.context = context;
        this.link = link;
        manager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        sensors[ACCELEROMETER] = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        sensors[GYRO] = first(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_GYROSCOPE);
        sensors[MAGNETOMETER] = first(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_MAGNETIC_FIELD);
        rotation = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        rate = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        userAcceleration = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        gravity = sensors[ACCELEROMETER];
        thread.start();
        handler = new Handler(thread.getLooper());
        displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { cachedPortraitRotation = readPortraitSensorRotation(); }
            @Override public void onDisplayRemoved(int id) { cachedPortraitRotation = readPortraitSensorRotation(); }
            @Override public void onDisplayChanged(int id) { cachedPortraitRotation = readPortraitSensorRotation(); }
        };
        if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        handler.post(() -> cachedPortraitRotation = readPortraitSensorRotation());
    }

    private Sensor first(int type, int otherwise) {
        Sensor s = manager.getDefaultSensor(type);
        return s != null ? s : manager.getDefaultSensor(otherwise);
    }

    /** iOS wants a sample of `sensor` every `us` microseconds; 0: none. */
    synchronized void rate(int sensor, int us) {
        if (sensor < 1 || sensor > 5 || micros[sensor] == us) return;
        if (us != 0) refreshDisplayRotation();
        if (sensor == DEVICE_MOTION) {
            if (rotation == null) return;
            if (micros[sensor] != 0) manager.unregisterListener(motion);
            micros[sensor] = us;
            if (us == 0) return;
            int at = Math.max(us, FASTEST_US);
            manager.registerListener(motion, rotation, at, handler);
            if (rate != null) manager.registerListener(motion, rate, at, handler);
            if (userAcceleration != null) manager.registerListener(motion, userAcceleration, at, handler);
        } else if (sensor == ORIENTATION) {
            if (micros[sensor] != 0 && gravity != null) manager.unregisterListener(orientation, gravity);
            micros[sensor] = us;
            held = 0;
            flatOrientation = 0;
            if (us != 0) {
                if (gravity != null) manager.registerListener(orientation, gravity, Math.max(us, 50_000), handler);
                if (pendingResync && displayOrientation != 1) {
                    // A resync was requested while ORIENTATION was still off; complete it now
                    // so SpringBoard observes portrait -> displayOrientation.
                    pendingResync = false;
                    pulseOrientation();
                } else {
                    // Ordinary enable or reconnect: report the current orientation directly
                    // without pulsing portrait.
                    int cur = effectiveOrientation();
                    held = cur;
                    link.sensor(System.nanoTime(), ORIENTATION, held, 0, 0);
                }
            }
        } else {
            if (sensors[sensor] == null) return;
            if (micros[sensor] != 0) manager.unregisterListener(this, sensors[sensor]);
            micros[sensor] = us;
            if (us != 0) manager.registerListener(this, sensors[sensor], Math.max(us, FASTEST_US), handler);
        }
    }

    /** Refresh cached portrait sensor rotation (e.g. when the activity moves between displays). */
    void refreshDisplayRotation() {
        handler.post(() -> cachedPortraitRotation = readPortraitSensorRotation());
    }

    /** All off: the link is gone (a new one says again what it wants). */
    synchronized void off() {
        manager.unregisterListener(this);
        manager.unregisterListener(motion);
        manager.unregisterListener(orientation);
        handler.removeCallbacks(pulseFollowup);
        java.util.Arrays.fill(micros, 0);
        flatOrientation = 0;
        pendingResync = false;
        reportOrientation = false;
    }

    void quit() {
        off();
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        thread.quitSafely();
    }

    static Display currentDisplay(Context context) {
        Display d = null;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                d = context.getDisplay();
            } catch (UnsupportedOperationException ignored) {
                // Non-visual context; fall back to the default display below.
            }
        }
        if (d == null) {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) d = wm.getDefaultDisplay();
        }
        return d;
    }

    /**
     * Fixed rotation from Android's hardware sensor axes to the guest's portrait device frame.
     * Independent of the current UI display rotation so CoreMotion stays device-relative when
     * the activity rotates freely (portrait-natural phones: ROTATION_0; landscape-natural
     * tablets/foldables where natural landscape is guest LandscapeLeft: ROTATION_270).
     */
    private int readPortraitSensorRotation() {
        return portraitSensorRotation(currentDisplay(context));
    }

    static int portraitSensorRotation(Display display) {
        Display.Mode mode = display == null ? null : display.getMode();
        return mode == null ? Surface.ROTATION_0 :
                MotionAxes.portraitRotation(mode.getPhysicalWidth(), mode.getPhysicalHeight());
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float[] v = e.values;
        // Sensor events are stamped on elapsedRealtimeNanos' clock, the link's is the
        // monotonic one (System.nanoTime), which stops while the phone sleeps.
        long nanos = e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime());
        int rot = cachedPortraitRotation;
        float sx = MotionAxes.remapX(rot, v[0], v[1]);
        float sy = MotionAxes.remapY(rot, v[0], v[1]);
        Sensor s = e.sensor;
        if (s == sensors[ACCELEROMETER]) link.sensor(nanos, ACCELEROMETER, -sx / G, -sy / G, -v[2] / G);
        else if (s == sensors[GYRO]) link.sensor(nanos, GYRO, sx, sy, v[2]);
        else if (s == sensors[MAGNETOMETER]) link.sensor(nanos, MAGNETOMETER, sx, sy, v[2]);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // Device motion: a sample with each attitude, with the latest rotation rate and user
    // acceleration (none if older than a tenth of a second: that sensor is not reporting).
    private final Sensor rotation, rate, userAcceleration;
    private final float[] lastRate = new float[3], lastAcceleration = new float[3];
    private long rateTime, accelerationTime;
    private final float[] quaternion = new float[4];
    private final float[] motionSample = new float[10];
    private final SensorEventListener motion = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            // Keep cached rate and userAcceleration in natural sensor coordinates and
            // remap them with the same display rotation as the attitude when emitting,
            // so a live display rotation never mixes two coordinate frames in one sample.
            if (e.sensor == rate) {
                System.arraycopy(e.values, 0, lastRate, 0, 3);
                rateTime = e.timestamp;
                return;
            }
            if (e.sensor == userAcceleration) {
                // iOS's is in g, and the acceleration itself (Android's is the force).
                for (int i = 0; i < 3; ++i) lastAcceleration[i] = -e.values[i] / G;
                accelerationTime = e.timestamp;
                return;
            }
            int rot = cachedPortraitRotation;
            SensorManager.getQuaternionFromVector(quaternion, e.values);  // w, x, y, z
            float[] m = motionSample;
            java.util.Arrays.fill(m, 0f);
            MotionAxes.remapQuaternion(rot, quaternion, m);
            if (Math.abs(e.timestamp - rateTime) < 100_000_000L) {
                m[4] = MotionAxes.remapX(rot, lastRate[0], lastRate[1]);
                m[5] = MotionAxes.remapY(rot, lastRate[0], lastRate[1]);
                m[6] = lastRate[2];
            }
            if (Math.abs(e.timestamp - accelerationTime) < 100_000_000L) {
                m[7] = MotionAxes.remapX(rot, lastAcceleration[0], lastAcceleration[1]);
                m[8] = MotionAxes.remapY(rot, lastAcceleration[0], lastAcceleration[1]);
                m[9] = lastAcceleration[2];
            }
            link.deviceMotion(e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()), m);
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    void refreshOrientation() {
        handler.post(() -> {
            synchronized (MotionSensors.this) {
                if (gravity == null) {
                    if (micros[ORIENTATION] != 0) {
                        int cur = effectiveOrientation();
                        held = cur;
                        link.sensor(System.nanoTime(), ORIENTATION, cur, 0, 0);
                    }
                } else {
                    reportOrientation = true;
                }
            }
        });
    }

    // Which way up, sent on change or refresh. UIDeviceOrientation's numbers: 1 portrait,
    // 2 upside down, 3 landscape with the top to the left, 4 to the right, 5 face up, 6 face
    // down. Held up (gravity half or more in the screen's plane), the one whose way down is
    // nearest gravity's, kept until gravity is 60 degrees from it (15 past halfway to the next):
    // a phone held for reading leans back a long way. Lying (0.9 g across the screen): face up
    // or down. In between: what it was.
    private final Sensor gravity;
    private int displayOrientation = 1;  // UIDeviceOrientation synced to Android's display rotation (1..4)
    private int flatOrientation;         // 0=upright, 5=face up, 6=face down (from gravity Z)
    private int held;  // what was sent last; 0: none since it was turned on
    private boolean reportOrientation;
    private boolean pendingResync;  // resync requested before iOS enabled ORIENTATION
    private final Runnable pulseFollowup = this::completeOrientationPulse;

    private synchronized void completeOrientationPulse() {
        if (micros[ORIENTATION] == 0) return;
        // Always complete the synthetic portrait transition with the upright display
        // orientation (1..4), not face-up/face-down (5..6), so a landscape tablet lying flat
        // still delivers a real landscape transition to SpringBoard.
        int target = displayOrientation;
        held = target;
        link.sensor(System.nanoTime(), ORIENTATION, target, 0, 0);
    }

    private int effectiveOrientation() {
        return flatOrientation != 0 ? flatOrientation : displayOrientation;
    }

    /** Seeds the kernel's cached host orientation (for copyEvent) without emitting a HID event. */
    synchronized void seedHostOrientation() {
        link.sensor(0, ORIENTATION, effectiveOrientation(), 0, 1);
    }

    /** Syncs iOS's UIDeviceOrientation directly with Android's display quarter-turns (0..3). */
    synchronized void setDisplayQuarterTurns(int q) {
        int orient;
        switch (q & 3) {
            case 1:  orient = 3; break;  // LandscapeLeft (90 deg CCW)
            case 2:  orient = 2; break;  // PortraitUpsideDown (180 deg)
            case 3:  orient = 4; break;  // LandscapeRight (90 deg CW)
            default: orient = 1; break;  // Portrait
        }
        // A rotation reaches us again at layout. Replaying the old face-up/down
        // reading then can cancel the turn before iOS has laid out the app.
        if (orient == displayOrientation) return;
        displayOrientation = orient;
        if (micros[ORIENTATION] != 0 && held != orient) {
            held = orient;
            link.sensor(System.nanoTime(), ORIENTATION, orient, 0, 0);
        } else {
            link.sensor(0, ORIENTATION, orient, 0, 1);
        }
    }

    /**
     * Re-emits a non-portrait orientation once SpringBoard actually shows the Home Screen.
     * Early boot sends the initial orientation as soon as locationd sets ReportInterval,
     * before SpringBoard is listening; pulsing portrait -> current orientation lets
     * SpringBoard pick up landscape on first boot without requiring a physical rotation.
     */
    synchronized void resyncOrientation() {
        if (displayOrientation == 1) return;
        if (micros[ORIENTATION] == 0) {
            pendingResync = true;
            return;
        }
        pendingResync = false;
        pulseOrientation();
    }

    private void pulseOrientation() {
        // Mark the temporary portrait transition pulse synthetic (y=1) so the kernel keeps
        // the real host orientation in copyEvent() throughout the 200 ms interval.
        handler.removeCallbacks(pulseFollowup);
        link.sensor(0, ORIENTATION, displayOrientation, 0, 1);
        held = 1;
        link.sensor(System.nanoTime(), ORIENTATION, 1, 1, 0);
        handler.postDelayed(pulseFollowup, 200);
    }
    private final SensorEventListener orientation = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            // Preserve UIDeviceOrientationFaceUp (5) and FaceDown (6) from gravity Z while
            // returning to Android's display-derived orientation (1..4) whenever upright.
            synchronized (MotionSensors.this) {
                int fromG = MotionAxes.fromGravity(e.values, G, cachedPortraitRotation, effectiveOrientation());
                int nextFlat = (fromG == 5 || fromG == 6) ? fromG : 0;
                boolean unchanged = nextFlat == flatOrientation;
                boolean forced = reportOrientation;
                if (unchanged && !forced) return;
                reportOrientation = false;
                flatOrientation = nextFlat;
                // First touch refreshes the last turn unless gravity actually changed.
                int cur = unchanged && held == displayOrientation ? held : effectiveOrientation();
                if (micros[ORIENTATION] != 0 && (cur != held || forced)) {
                    held = cur;
                    long nanos = e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime());
                    link.sensor(nanos, ORIENTATION, cur, 0, 0);
                } else {
                    link.sensor(0, ORIENTATION, cur, 0, 1);
                }
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };
}
