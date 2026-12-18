// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** One foreground subscription shared by all readers. No history or location data. */
final class MotionLink implements SensorEventListener {
    // The order, units and validity bits are shared with guest/panel/Motion.h.
    private static final int[] TYPES = {Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION,
            Sensor.TYPE_ROTATION_VECTOR};
    private Display display;
    private final SensorManager manager;
    private final long[] times = new long[TYPES.length];
    private final float[] values = new float[15];
    private float headingError;
    private final float[] quaternion = new float[4], portrait = new float[4];
    private final float[] matrix = new float[9], angles = new float[3];
    private boolean magnetic;
    private Handler worker;
    private static MotionLink instance;
    private int users;
    private long until;
    private int accuracy;
    private boolean listening;
    private Runnable expire;

    private synchronized void expire(Handler owner) {
        // removeCallbacks cannot cancel a callback already waiting for this lock.
        if (!listening || worker != owner) return;
        long left = until - SystemClock.uptimeMillis();
        if (left > 0) owner.postDelayed(expire, left);
        else stop();
    }

    // A blocked accept can outlive LocalServerSocket.close(). Rebinding the same
    // abstract name in onStart then leaves the new activity without a listener.
    // Keep the endpoint for the process lifetime, but sample only while visible.
    private MotionLink(SensorManager manager, LocalServerSocket socket) {
        this.manager = manager;
        new Thread(() -> serve(socket), "motion-link").start();
    }

    static synchronized MotionLink start(Context activity) {
        if (instance == null) {
            SensorManager manager = activity.getApplicationContext().getSystemService(SensorManager.class);
            if (manager == null) return null;
            try {
                instance = new MotionLink(manager, new LocalServerSocket("idroid.motion." + Process.myUid()));
            } catch (IOException e) {
                Log.w("iDroid", "Cannot open motion link", e);
                return null;
            }
        }
        synchronized (instance) {
            instance.users++;
            instance.refreshDisplay(activity);
        }
        return instance;
    }

    synchronized void refreshDisplay(Context activity) {
        display = MotionSensors.currentDisplay(activity);
    }

    private void serve(LocalServerSocket socket) {
        while (true) {
            try (LocalSocket client = socket.accept()) {
                if (client.getPeerCredentials().getUid() != Process.myUid()) continue;
                synchronized (this) {
                    if (users == 0) continue;
                    byte[] data = sample();
                    if (data != null) client.getOutputStream().write(data);
                }
            } catch (IOException ignored) { }  // A reader can leave before the reply.
        }
    }

    synchronized void release() {
        if (--users != 0) return;
        display = null;
        stop();
        if (worker != null) {
            worker.getLooper().quitSafely();
            worker = null;
            expire = null;
        }
    }

    private byte[] sample() {
        until = SystemClock.uptimeMillis() + 3000;
        if (!listening) {
            if (worker == null) {
                HandlerThread thread = new HandlerThread("panel-motion");
                thread.start();
                Handler owner = new Handler(thread.getLooper());
                worker = owner;
                expire = () -> expire(owner);
            }
            for (int type : TYPES) {
                Sensor sensor = manager.getDefaultSensor(type);
                boolean registered = sensor != null && manager.registerListener(this, sensor, 20000, worker);
                if (type == Sensor.TYPE_ROTATION_VECTOR) {
                    magnetic = registered;
                    if (!registered) {
                        Sensor game = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
                        registered = game != null && manager.registerListener(this, game, 20000, worker);
                    }
                }
                listening |= registered;
            }
            if (!listening) return null;
            worker.postDelayed(expire, 3000);
        }
        long now = SystemClock.elapsedRealtimeNanos();
        int mask = 0;
        for (int i = 0; i < times.length; i++) {
            if (times[i] != 0 && now - times[i] <= 1000000000L) mask |= 1 << i;
        }
        // Bit 6 reports the north reference even while the first sample is pending.
        if (magnetic) mask |= 1 << 6;
        ByteBuffer data = ByteBuffer.allocate(152).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(mask).putInt(accuracy).putLong(now);
        for (long time : times) data.putLong(time);
        // Remap the entire snapshot together, including samples cached before a fold.
        int rotation = MotionSensors.portraitSensorRotation(display);
        for (int i = 0; i < 15; i += 3) {
            float x = values[i], y = values[i + 1];
            data.putFloat(MotionAxes.remapX(rotation, x, y));
            data.putFloat(MotionAxes.remapY(rotation, x, y)).putFloat(values[i + 2]);
        }
        MotionAxes.remapQuaternion(rotation, quaternion, portrait);
        for (float component : portrait) data.putFloat(component);
        SensorManager.getRotationMatrixFromVector(matrix, portrait);
        SensorManager.getOrientation(matrix, angles);
        data.putFloat(magnetic ? (float)((Math.toDegrees(angles[0]) + 360) % 360) : -1);
        data.putFloat(magnetic ? headingError : -1);
        return data.array();
    }

    private void stop() {
        if (!listening) return;
        listening = false;
        worker.removeCallbacks(expire);
        manager.unregisterListener(this);
        Arrays.fill(times, 0);
        Arrays.fill(values, 0);
        Arrays.fill(quaternion, 0);
        accuracy = 0;
    }

    @Override public synchronized void onSensorChanged(SensorEvent event) {
        if (!listening || worker.getLooper() != android.os.Looper.myLooper()) return;
        int type = event.sensor.getType();
        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR) type = Sensor.TYPE_ROTATION_VECTOR;
        for (int i = 0; i < TYPES.length; i++) {
            if (type != TYPES[i] || event.timestamp <= times[i]) continue;
            float[] v = event.values;
            if (i == 5) {
                SensorManager.getQuaternionFromVector(quaternion, v);
                headingError = v.length > 4 && v[4] >= 0 ? (float)Math.toDegrees(v[4]) : -1;
            } else System.arraycopy(v, 0, values, 3 * i, 3);
            if (i == 2) accuracy = event.accuracy;
            times[i] = event.timestamp;
            return;
        }
    }
    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
