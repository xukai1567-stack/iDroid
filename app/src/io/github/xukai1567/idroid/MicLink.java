// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import android.util.Log;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;

final class MicLink {
    private static final String KEY = "guestMicrophone";
    static final int REQUEST = 396;
    private static final String PCM = "mic-pcm.fifo";
    private static final String DEMAND = "mic-demand.fifo";
    private final MainActivity panel;
    private volatile Thread worker;
    private final Object gate = new Object();
    private FileDescriptor wakeWriter;  // guarded by gate

    static boolean optedIn(Context c) {
        return c.getSharedPreferences("panel", 0).getBoolean(KEY, false);
    }

    static boolean enabled(Context c) {
        return optedIn(c) &&
                c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static void toggle(Activity a, boolean on) {
        if (on && a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST);
            return;
        }
        a.getSharedPreferences("panel", 0).edit().putBoolean(KEY, on).apply();
    }

    MicLink(MainActivity panel) { this.panel = panel; }

    // 只有冷启动能增加输入设备。重连时只检查现有通道，不给运行中的系统补建。
    static void prepare(Context c, File home) {
        if (!enabled(c)) {
            removePipes(home);
            return;
        }
        for (String name : new String[]{PCM, DEMAND}) {
            try {
                Os.mkfifo(new File(home, name).getPath(), 0600);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EEXIST) {
                    Log.w("MicLink", "FIFO unavailable", e);
                    removePipes(home);
                    return;
                }
            }
        }
        if (!prepared(home)) removePipes(home);
    }

    private static void removePipes(File home) {
        for (String name : new String[]{PCM, DEMAND}) {
            String path = new File(home, name).getPath();
            try {
                StructStat st = Os.lstat(path);
                if (OsConstants.S_ISFIFO(st.st_mode) && st.st_uid == Os.getuid()) Os.remove(path);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) Log.w("MicLink", "Cannot remove microphone FIFO", e);
            }
        }
    }

    private static boolean privatePipe(StructStat st) {
        return OsConstants.S_ISFIFO(st.st_mode) && st.st_uid == Os.getuid() &&
                st.st_nlink == 1 && (st.st_mode & 07777) == 0600;
    }

    private static boolean prepared(File home) {
        try {
            return privatePipe(Os.lstat(new File(home, PCM).getPath())) &&
                    privatePipe(Os.lstat(new File(home, DEMAND).getPath()));
        } catch (ErrnoException e) {
            return false;
        }
    }

    static boolean available(Context c) {
        if (Device.current(c) != Device.PHONE) return false;
        if (!enabled(c)) {
            removePipes(c.getFilesDir());
            return false;
        }
        return prepared(c.getFilesDir());
    }

    void focus(boolean focused) {
        synchronized (gate) {
            if (!focused || !enabled(panel) || Device.current(panel) != Device.PHONE) {
                Thread old = worker;
                worker = null;
                if (old != null) old.interrupt();
                // interrupt 不能保证唤醒 native poll。关闭写端让读端收到 POLLHUP。
                close(wakeWriter);
                wakeWriter = null;
            } else if (worker == null) {
                worker = new Thread(this::serve, "mic-link");
                worker.start();
            }
        }
    }

    private static void close(FileDescriptor fd) {
        if (fd != null) try { Os.close(fd); } catch (ErrnoException ignored) {}
    }

    private FileDescriptor pipe(String name) throws Exception {
        // 宿主侧不进入客体文件系统。保持读写端以便在音频服务重启时继续等待。
        File file = new File(panel.getFilesDir(), name);
        FileDescriptor fd = Os.open(file.getPath(), OsConstants.O_RDWR | OsConstants.O_CLOEXEC |
                OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
        try {
            if (!privatePipe(Os.fstat(fd)))
                throw new IOException("Expected private microphone pipe");
            return fd;
        } catch (Exception e) {
            close(fd);
            throw e;
        }
    }

    private static StructPollfd readable(FileDescriptor fd) {
        StructPollfd p = new StructPollfd();
        p.fd = fd;
        p.events = (short) OsConstants.POLLIN;
        return p;
    }

    private static int read(FileDescriptor fd, byte[] demand) throws Exception {
        try { return Os.read(fd, demand, 0, demand.length); }
        catch (ErrnoException e) {
            if (e.errno != OsConstants.EAGAIN) throw e;
            return 0;
        }
    }

    // 只有前台窗口读请求，录音设备随客体的输入周期启停。
    private synchronized void serve() {
        Thread current = Thread.currentThread();
        try {
            while (worker == current) {
                try {
                    serveDemand();
                    return;
                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    if (worker != current || !available(panel)) break;
                    Log.w("MicLink", "Input unavailable, waiting for fresh demand: "
                            + e.getClass().getSimpleName());
                }
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        } finally {
            synchronized (gate) {
                if (worker == current) worker = null;
            }
        }
    }

    // 游戏会把自身音效从扬声器播出，不加回声消除时麦克风会把它一起录回客体。
    // 平台不支持或创建失败时静默降级为无消除的原始录音。
    private static AcousticEchoCanceler echoCanceller(AudioRecord recorder) {
        if (!AcousticEchoCanceler.isAvailable()) return null;
        AcousticEchoCanceler echo = null;
        try {
            echo = AcousticEchoCanceler.create(recorder.getAudioSessionId());
            if (echo != null && echo.setEnabled(true) == AudioEffect.SUCCESS) return echo;
        } catch (RuntimeException e) {
            Log.w("MicLink", "Echo canceller unavailable", e);
        }
        if (echo != null) echo.release();
        return null;
    }

    private void serveDemand() throws Exception {
        FileDescriptor demand = null, pcm = null;
        AudioRecord recorder = null;
        AcousticEchoCanceler echo = null;
        FileDescriptor[] wake;
        synchronized (gate) {
            if (worker != Thread.currentThread()) return;
            wake = Os.pipe();
            wakeWriter = wake[1];
        }
        try {
            demand = pipe(DEMAND);
            StructPollfd[] wait = {readable(demand), readable(wake[0])};
            byte[] requests = new byte[65536];
            read(demand, requests); // 丢弃切到后台期间积累的请求。
            short[] samples = new short[480];
            int lead = samples.length * 4;
            byte[] data = new byte[lead * 2];
            int fade = 0;
            long last = 0, nextCheck = 0;
            while (worker == Thread.currentThread()) {
                if (last == 0) {
                    // 空闲时只等待请求或失焦。
                    Os.poll(wait, -1);
                    if (worker != Thread.currentThread() || wait[1].revents != 0) return;
                    if ((wait[0].revents & OsConstants.POLLIN) == 0) throw new IOException("Mic poll failed");
                }
                long now = SystemClock.elapsedRealtime();
                if (read(demand, requests) > 0) last = now;
                if (last == 0 || now - last > 200) {
                    last = 0;
                    if (recorder != null) {
                        if (echo != null) {
                            echo.release();
                            echo = null;
                        }
                        recorder.release();
                        recorder = null;
                        Os.close(pcm);
                        pcm = null;
                    }
                    continue;
                }
                if (recorder == null) {
                    if (!enabled(panel)) return;
                    pcm = pipe(PCM);
                    // 上一段录音结束时宿主可能已多送了几帧，不能带入下一段。
                    read(pcm, requests);
                    fade = 0;
                    int min = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT);
                    recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000,
                            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 7680));
                    if (worker != Thread.currentThread() || !enabled(panel)) return;
                    nextCheck = SystemClock.elapsedRealtime() + 100;
                    recorder.startRecording();
                    if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                        throw new IOException("AudioRecord did not start");
                    echo = echoCanceller(recorder);
                }
                // 设备暂时没有数据时也要响应失焦和客体停止录音，不能阻塞在 read。
                int n = recorder.read(samples, 0, samples.length, AudioRecord.READ_NON_BLOCKING);
                if (worker != Thread.currentThread()) return;
                // 失焦由 focus 立即处理。录音期间定期复核系统授权，避免逐帧查询。
                now = SystemClock.elapsedRealtime();
                if (now >= nextCheck) {
                    if (!enabled(panel)) return;
                    nextCheck = now + 100;
                }
                if (n < 0) throw new IOException("AudioRecord read failed: " + n);
                if (n == 0) {
                    Thread.sleep(5);
                    continue;
                }
                // 首批有效数据与 10 ms 静音一起写入，避免设备预热时提前耗尽缓冲。
                // 前 48 帧淡入。前半段始终留空，后半段只写本次采集到的帧。
                for (int i = 0; i < n; i++) {
                    // 数字麦克风输入会再经过客体的增益处理，预留余量。
                    int v = samples[i] / 8;
                    if (fade + i < 48) v = v * (fade + i) / 48;
                    int offset = lead + 4 * i;
                    data[offset] = data[offset + 2] = (byte)v;
                    data[offset + 1] = data[offset + 3] = (byte)(v >> 8);
                }
                // 只把最后一次非阻塞写入与失焦串行化，录音设备的启停不能阻塞 UI。
                synchronized (gate) {
                    if (worker != Thread.currentThread()) return;
                    try {
                        int prefix = fade == 0 ? lead : 0;
                        Os.write(pcm, data, lead - prefix, prefix + n * 4);
                        fade = Math.min(48, fade + n);
                    }
                    catch (ErrnoException e) { if (e.errno != OsConstants.EAGAIN) throw e; }
                }
            }
        } finally {
            synchronized (gate) {
                // 失焦时写端可能已经关闭。
                close(wakeWriter);
                wakeWriter = null;
            }
            close(wake[0]);
            close(pcm);
            close(demand);
            if (echo != null) echo.release();
            if (recorder != null) recorder.release();
        }
    }
}
