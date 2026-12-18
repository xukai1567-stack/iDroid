// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.net.Uri;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

/**
 * The firmware's download (FirmwareDownload) and then its install (FirmwareInstall), in the
 * foreground with a notification, so that they go on while the user is elsewhere and the
 * screen is off: they take a while.
 */
public final class DownloadService extends Service {
    static final String START = "io.github.xukai1567.idroid.download.START", PAUSE = "io.github.xukai1567.idroid.download.PAUSE";
    private static final String CLEAN = "io.github.xukai1567.idroid.download.CLEAN";
    private static final String CHANNEL = "download";
    private static final int NOTIFICATION = 1;

    private static FirmwareDownload running;  // main thread; also while the install runs
    private static volatile FirmwareInstall installing;
    private static volatile boolean localRun;
    private static volatile boolean cancelled;
    private static boolean cleaning;  // main thread
    static boolean cleaning() { return cleaning; }
    static void clean(Context c, Device device) {
        c.startService(new Intent(c, DownloadService.class).setAction(CLEAN).putExtra("model", device.model));
    }
    static boolean localRunning() { return localRun; }
    // Started from the guide on screen, so a plain start is allowed; the service then puts itself
    // in the foreground, and a phone that refuses that leaves no foreground owed (see onStartCommand).
    static void startLocal(Context c, Uri uri) {
        c.startService(new Intent(c, DownloadService.class).setAction(START).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static void start(Context c) {
        c.startService(new Intent(c, DownloadService.class).setAction(START));
    }

    static void pause(Context c) {
        c.startService(new Intent(c, DownloadService.class).setAction(PAUSE));
    }

    static boolean running() {
        return running != null;
    }

    static boolean installing() {
        return installing != null;
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (PAUSE.equals(action)) {
            if (cleaning) return START_NOT_STICKY;
            if (localRun) { cancelled = true; if (installing != null) installing.stop(); return START_NOT_STICKY; }
            if (installing != null) return START_NOT_STICKY;  // it would start over: it goes on
            if (running != null) running.stop();
            else stopSelf();
            return START_NOT_STICKY;
        }
        final Uri local = intent == null ? null : intent.getData();
        final boolean cleanup = CLEAN.equals(action);
        // The first foreground notification is built before the worker starts.
        if (running == null) {
            cleaning = cleanup;
            localRun = !cleanup && local != null;
        }
        try {
            // Name the manifest's type: some Android 17 phones take a foreground service started
            // without one as of type "none" and refuse it (InvalidForegroundServiceTypeException).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else
                startForeground(NOTIFICATION, notification());
        } catch (RuntimeException e) {
            // Refused all the same: rather than the app ending, the work goes on as a plain
            // service, so best with iDroid open.
            Log.w("iDroid", "firmware download: not let into the foreground", e);
        }
        if (running != null) return START_NOT_STICKY;
        final FirmwareDownload d = new FirmwareDownload(this);
        running = d;
        cancelled = false;
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:download");
        wake.acquire();
        wifi = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroid:download");
        if (local == null && !cleanup) wifi.acquire();
        new Thread(() -> {
            try {
                if (cleanup) {
                    int notice = clearStaging(intent.getStringExtra("model"));
                    main.post(() -> Toast.makeText(this, notice, Toast.LENGTH_LONG).show());
                } else if (local != null) {
                    installing = new FirmwareInstall(this, local);
                    if (!cancelled && !Kernel.hasFirmware(this)) installing.run();
                } else {
                    if (!FirmwareDownload.downloaded(this)) d.run();
                    else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE;
                    if (!cancelled && FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE && !Kernel.hasFirmware(this)) {
                        installing = new FirmwareInstall(this);
                        if (!cancelled) installing.run();
                    }
                }
            } finally {
                main.post(() -> {
                    main.removeCallbacks(update);
                    running = null;
                    installing = null;
                    localRun = false;
                    cleaning = false;
                    if (wake.isHeld()) wake.release();
                    if (wifi.isHeld()) wifi.release();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    // Refused the foreground, the progress was a plain notification: remove it too.
                    getSystemService(NotificationManager.class).cancel(NOTIFICATION);
                    stopSelf();
                });
            }
        }, "firmware download").start();
        if (!cleanup) main.postDelayed(update, 1000);
        return START_NOT_STICKY;
    }

    // Android 15+ limits background dataSync time. End the service promptly;
    // the worker retains completed download chunks and releases its locks in finally.
    @Override
    public void onTimeout(int startId, int fgsType) {
        cancelled = true;
        FirmwareDownload download = running;
        FirmwareInstall install = installing;
        main.removeCallbacks(update);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        if (install != null) install.stop();
        if (download != null) download.stop();
    }

    // 清理和安装共用服务的任务槽。确认后设备可能已改变，须在切换锁内重新核对。
    private int clearStaging(String model) {
        synchronized (Kernel.class) {
            Device device = Device.current(this);
            if (!device.model.equals(model) || Kernel.hasFirmware(this)) return R.string.staging_changed;
            try {
                FirmwareStaging.clear(device.home(this));
                return R.string.staging_cleared;
            } catch (IOException | RuntimeException e) {
                Log.w("iDroid", "Could not clean unfinished install", e);
                return R.string.staging_failed;
            }
        }
    }
    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            if (running == null) return;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
            main.postDelayed(this, 1000);
        }
    };

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW));
        FirmwareDownload.Status s = FirmwareDownload.status;
        boolean install = installing != null;
        String text;
        int permille;
        if (cleaning) {
            text = getString(R.string.staging_working);
            permille = 0;
        } else if (install) {
            FirmwareInstall.Status i = FirmwareInstall.status;
            permille = (int) (i.done * 1000 / FirmwareInstall.total());
            text = SetupActivity.installStep(this) + " · " + permille / 10 + " % · " + FirmwareInstall.progressDetail(this);
        } else if (localRun) {
            permille = 0;
            text = getString(R.string.local_install);
        } else {
            permille = (int) (s.done * 1000 / FirmwareDownload.total(this));
            text = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(FirmwareDownload.total(this)));
            if (s.phase == FirmwareDownload.Phase.DOWNLOADING && s.speed > 0)
                text += " · " + getString(R.string.firmware_speed, Setup.bytes((long) s.speed),
                        Setup.duration(this, (long) ((FirmwareDownload.total(this) - s.done) / s.speed)));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 1,
                new Intent(this, DownloadService.class).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(Device.current(this).words(getString(cleaning ? R.string.firmware_title
                        : install || localRun ? R.string.notification_title_install : R.string.notification_title)))
                .setContentText(text)
                .setProgress(1000, permille, cleaning)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open);
        if (!cleaning && (!install || localRun))
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(localRun ? R.string.local_cancel : R.string.firmware_pause), pause).build());
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
