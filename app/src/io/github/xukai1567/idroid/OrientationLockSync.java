// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/**
 * Synchronizes Android's MainActivity rotation lock state with iOS's SpringBoard
 * orientation lock without requesting WRITE_SETTINGS.
 */
final class OrientationLockSync {
    /** Told (any thread) that currentRequestedOrientation may have changed. */
    interface Listener {
        void onRequestedOrientationChanged();
    }

    private static final String TAG = "iDroid";
    /** iOS's lock, "0\n" or "1\n": idroid-installd writes it through /dev/idroid-orientation-lock. */
    private static final String FILE_NAME = "orientation-lock";
    /** Android's setting as iOS confirmed it for the running boot (OrientationLockSyncState.syncedAndroid). */
    private static final String SYNCED_NAME = "orientation-lock.synced";
    private static final Object STATE_LOCK = new Object();

    private static BootStats syncedBoot;
    private static Device syncedDevice;
    private static OrientationLockSyncState sharedState;
    private static long pushSeq;
    private static int savedSynced = -1;  // what SYNCED_NAME holds for sharedState

    /** A new system is about to boot: what the last one said goes. */
    static void forget(Context c) {
        File home = Kernel.home(c);
        new File(home, FILE_NAME).delete();
        new File(home, SYNCED_NAME).delete();
    }

    private final Context app;
    private final Device device;
    private final Listener listener;
    private final BooleanSupplier orientationSettled;
    private final Runnable resyncOrientation;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ContentObserver settingsObserver;
    private FileObserver fileObserver;
    private Runnable pendingPushTask;
    private Runnable reconcileTask;
    private boolean started;

    /**
     * `orientationSettled` says whether SpringBoard has been shown the panel's orientation
     * since its Home Screen came up (PanelView.orientationSettled); onOrientationSettled is
     * to be called when that becomes so. `resyncOrientation` shows it again (any thread).
     */
    OrientationLockSync(Context context, Device device, Listener listener, BooleanSupplier orientationSettled,
                        Runnable resyncOrientation) {
        this.app = context.getApplicationContext();
        this.device = device;
        this.listener = listener;
        this.orientationSettled = orientationSettled;
        this.resyncOrientation = resyncOrientation;
    }

    int initialRequestedOrientation() {
        boolean androidLocked = readAndroidLocked();
        synchronized (STATE_LOCK) {
            if (sharedState != null && syncedDevice == device) {
                return toRequestedOrientation(sharedState.activityMode());
            }
        }
        OrientationLockSyncState preview = new OrientationLockSyncState(device == Device.PAD, androidLocked);
        return toRequestedOrientation(preview.activityMode());
    }

    int currentRequestedOrientation() {
        synchronized (STATE_LOCK) {
            if (sharedState != null && syncedDevice == device) {
                return toRequestedOrientation(sharedState.activityMode());
            }
        }
        return initialRequestedOrientation();
    }

    @SuppressWarnings("deprecation")  // FileObserver(File, int) requires API 29
    void start() {
        Uri uri = Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION);
        File dir = device.home(app);
        dir.mkdirs();

        ContentObserver so = new ContentObserver(mainHandler) {
            @Override
            public void onChange(boolean selfChange) {
                onAndroidSettingChanged();
            }
        };
        FileObserver fo = new FileObserver(dir.getPath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, String path) {
                if (FILE_NAME.equals(path)) onGuestFileChanged();
            }
        };

        synchronized (STATE_LOCK) {
            if (started) return;
            started = true;
            settingsObserver = so;
            fileObserver = fo;
        }
        if (uri != null) {
            app.getContentResolver().registerContentObserver(uri, false, so);
        }
        fo.startWatching();
    }

    void stop() {
        ContentObserver so;
        FileObserver fo;
        synchronized (STATE_LOCK) {
            started = false;
            so = settingsObserver;
            settingsObserver = null;
            fo = fileObserver;
            fileObserver = null;
            if (pendingPushTask != null && sharedState != null) {
                sharedState.onPushFailed();  // sent again on the next start
            }
            cancelPendingPushLocked();
            cancelReconcileLocked();
        }
        if (so != null) app.getContentResolver().unregisterContentObserver(so);
        if (fo != null) fo.stopWatching();
    }

    /** After Kernel.boot: `fresh` when this process booted a new system just now. */
    void onBootObserved(BootStats boot, boolean fresh) {
        boolean androidLocked = readAndroidLocked();
        int guestReport = fresh ? -1 : readGuestFile();
        boolean settled = orientationSettled.getAsBoolean();
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState state;
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (!fresh && sharedState != null && syncedBoot == boot && syncedDevice == device) {
                state = sharedState;
                decision = state.onResumeRunning(androidLocked, guestReport, settled, now);
            } else {
                cancelPendingPushLocked();
                cancelReconcileLocked();
                state = new OrientationLockSyncState(device == Device.PAD, androidLocked);
                if (fresh) {
                    savedSynced = -1;  // Kernel.boot removed the record (forget)
                    decision = state.onFreshBoot(androidLocked);
                } else {
                    // A system that an earlier app process booted (or this one, before this
                    // activity watched it): keep what iOS chose unless Android changed since.
                    savedSynced = readSynced();
                    decision = state.onReattach(androidLocked, savedSynced, guestReport);
                }
                sharedState = state;
                syncedBoot = boot;
                syncedDevice = device;
            }
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    void onHomeReady() {
        boolean settled = orientationSettled.getAsBoolean();
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState state;
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (sharedState == null || syncedDevice != device) {
                cancelPendingPushLocked();
                cancelReconcileLocked();
                sharedState = new OrientationLockSyncState(device == Device.PAD, readAndroidLocked());
                syncedDevice = device;
                savedSynced = -1;
            }
            state = sharedState;
            decision = state.onHomeReady(settled, now);
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    /** The panel has re-sent its orientation to SpringBoard (main thread). */
    void onOrientationSettled() {
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState state;
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (!started || sharedState == null || syncedDevice != device) return;
            state = sharedState;
            decision = state.onOrientationSettled(now);
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    private void onAndroidSettingChanged() {
        boolean androidLocked = readAndroidLocked();
        boolean settled = orientationSettled.getAsBoolean();
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState state;
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (!started || sharedState == null || syncedDevice != device) return;
            state = sharedState;
            decision = state.onAndroidChanged(androidLocked, settled, now);
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    private void onGuestFileChanged() {
        int guestReport = readGuestFile();
        if (guestReport == -1) return;
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState state;
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (!started || sharedState == null || syncedDevice != device) return;
            state = sharedState;
            decision = state.onGuestReport(guestReport == 1, now);
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    /** The echo window of a push ended: whatever iOS last said, without waiting for another report. */
    private void reconcile(OrientationLockSyncState state, Runnable task) {
        int guestReport = readGuestFile();
        long now = SystemClock.uptimeMillis();
        OrientationLockSyncState.Decision decision;
        long seq;
        synchronized (STATE_LOCK) {
            if (reconcileTask != task) return;
            reconcileTask = null;
            if (!started || sharedState != state) return;
            decision = state.onEchoWindowExpired(guestReport, now);
            seq = settleLocked(state, decision, now);
        }
        applyDecision(state, decision, seq);
    }

    /**
     * After a transition: a new command replaces the one waiting, none waits once nothing is
     * pending, the echo window's end is watched, and a confirmed setting is recorded. Returns
     * the sequence number the decision's push belongs to.
     */
    private long settleLocked(OrientationLockSyncState state, OrientationLockSyncState.Decision decision, long now) {
        if (decision.shouldPush || !state.hasPendingPush()) cancelPendingPushLocked();
        scheduleReconcileLocked(state);
        int synced = state.syncedAndroid();
        if (synced != -1 && synced != savedSynced && writeSynced(synced)) savedSynced = synced;
        return pushSeq;
    }

    private void applyDecision(OrientationLockSyncState state,
                               OrientationLockSyncState.Decision decision,
                               long seq) {
        listener.onRequestedOrientationChanged();
        if (!decision.shouldPush) return;
        if (decision.unlockFirst) {
            boolean send;
            synchronized (STATE_LOCK) {
                if (!current(seq, state)) return;
                send = started;
            }
            if (send) Installer.setOrientationLocked(app, device, false);  // its echo is not the lock's
        }
        if (decision.resyncFirst) {
            boolean send;
            synchronized (STATE_LOCK) {
                if (!current(seq, state)) return;
                send = started;
            }
            if (send) resyncOrientation.run();  // the lock follows after the settle time
        }
        if (decision.pushDelayMs > 0L) {
            synchronized (STATE_LOCK) {
                if (!current(seq, state)) return;
                if (!started) {
                    state.onPushFailed();
                    scheduleReconcileLocked(state);
                    return;
                }
                pendingPushTask = () -> sendPush(seq, state, decision.pushLocked);
                mainHandler.postDelayed(pendingPushTask, decision.pushDelayMs);
            }
        } else {
            sendPush(seq, state, decision.pushLocked);
        }
    }

    private void sendPush(long seq, OrientationLockSyncState state, boolean locked) {
        synchronized (STATE_LOCK) {
            if (!current(seq, state) || !state.hasPendingPush()) return;
            pendingPushTask = null;
            if (!started) {
                state.onPushFailed();
                scheduleReconcileLocked(state);
                return;
            }
            state.onPushSent(SystemClock.uptimeMillis());  // before the write: the echo may come at once
            scheduleReconcileLocked(state);
        }
        boolean ok = Installer.setOrientationLocked(app, device, locked);
        if (!ok) {
            synchronized (STATE_LOCK) {
                if (current(seq, state)) {
                    state.onPushFailed();
                    scheduleReconcileLocked(state);
                }
            }
        }
    }

    private static boolean current(long seq, OrientationLockSyncState state) {
        return seq == pushSeq && sharedState == state;
    }

    private void cancelPendingPushLocked() {
        ++pushSeq;
        if (pendingPushTask != null) {
            mainHandler.removeCallbacks(pendingPushTask);
            pendingPushTask = null;
        }
    }

    private void scheduleReconcileLocked(OrientationLockSyncState state) {
        cancelReconcileLocked();
        long deadline = state.pendingDeadlineMs();
        if (!started || deadline == 0L) return;
        Runnable task = new Runnable() {
            @Override
            public void run() {
                reconcile(state, this);
            }
        };
        reconcileTask = task;
        mainHandler.postAtTime(task, deadline);  // uptimeMillis, as the deadline
    }

    private void cancelReconcileLocked() {
        if (reconcileTask != null) {
            mainHandler.removeCallbacks(reconcileTask);
            reconcileTask = null;
        }
    }

    private boolean readAndroidLocked() {
        return Settings.System.getInt(app.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0) == 0;
    }

    private int readGuestFile() {
        return readFlag(new File(device.home(app), FILE_NAME));
    }

    private int readSynced() {
        return readFlag(new File(device.home(app), SYNCED_NAME));
    }

    private boolean writeSynced(int synced) {
        File dir = device.home(app);
        File part = new File(dir, SYNCED_NAME + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write((synced + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "orientation lock record", e);
            return false;
        }
        if (part.renameTo(new File(dir, SYNCED_NAME))) return true;
        Log.w(TAG, "orientation lock record: rename failed");
        part.delete();
        return false;
    }

    private static int readFlag(File f) {
        if (!f.isFile()) return -1;
        byte[] buf = new byte[32];
        int total = 0;
        try (FileInputStream in = new FileInputStream(f)) {
            while (total < buf.length) {
                int n = in.read(buf, total, buf.length - total);
                if (n < 0) break;
                total += n;
            }
        } catch (IOException ignored) {
            return -1;
        }
        return OrientationLockSyncState.parseReport(new String(buf, 0, total, StandardCharsets.UTF_8));
    }

    private static int toRequestedOrientation(int mode) {
        switch (mode) {
            case OrientationLockSyncState.MODE_UNLOCKED_OVERRIDE:
                return ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
            case OrientationLockSyncState.MODE_LOCKED_PORTRAIT:
                return ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
            case OrientationLockSyncState.MODE_LOCKED_CURRENT:
                return ActivityInfo.SCREEN_ORIENTATION_LOCKED;
            default:
                return ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
        }
    }
}
