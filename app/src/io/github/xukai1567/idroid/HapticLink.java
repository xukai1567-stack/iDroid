// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.function.IntSupplier;

/**
 * Where the phone's linear actuator ends: iOS's haptics, which it plays as a waveform on an
 * audio device (guest/audio). Android has no way to play a waveform on a motor, so this finds
 * the events in it (HapticDetector) and plays those (Haptics). The app listens while it is on
 * the screen; the guest's driver connects each time iOS starts the actuator (open_haptic in
 * kernel/bsd.cpp) and sends a record each IO cycle: 16-bit samples, 48 kHz, one channel.
 */
final class HapticLink implements Closeable {
    private static final String TAG = "iDroidHaptic";
    private static final int RATE = 48000;
    private static final int STOPPED_MS = 100;  // without a record: iOS stopped the actuator
    private static final int STARTED_MS = 3000;  // of the Home Screen: iOS has started

    private final Context app;
    private final LocalSocket bound;
    private final LocalServerSocket listener;
    private final DelayedSink sink;
    private volatile boolean closed;
    private LocalSocket current;  // guarded by this

    /** Null for macOS (its audio driver has no actuator) or if the socket cannot be made. */
    static HapticLink open(Context c, IntSupplier audioLatencyMs) {
        Device device = Device.current(c);
        if (device == Device.MAC) return null;
        try {
            return new HapticLink(c, device.home(c), audioLatencyMs);
        } catch (IOException e) {
            Log.w(TAG, "cannot serve haptics", e);
            return null;
        }
    }

    private HapticLink(Context c, File home, IntSupplier audioLatencyMs) throws IOException {
        app = c.getApplicationContext();
        File path = new File(home, "haptic.sock");  // beside the root: where ikernel looks
        path.delete();  // only here: as this link closes, the next one's may be there
        bound = new LocalSocket(LocalSocket.SOCKET_SEQPACKET);
        try {
            bound.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            listener = new LocalServerSocket(bound.getFileDescriptor());
        } catch (IOException e) {
            bound.close();
            throw e;
        }
        sink = new DelayedSink(() -> Haptics.of(app), audioLatencyMs);
        Thread t = new Thread(this::serve, "haptic-link");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            shutdown(bound.getFileDescriptor());  // ends accept()
            if (current != null) shutdown(current.getFileDescriptor());
        }
        sink.close();
    }

    private static void shutdown(FileDescriptor fd) {
        try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) { }
    }

    private void serve() {
        try {
            while (!closed) {
                LocalSocket accepted = listener.accept();
                try (LocalSocket peer = accepted) {
                    synchronized (this) {
                        if (closed) break;
                        current = peer;
                    }
                    // As it starts, iOS takes the charger it finds for one plugged in just now, and
                    // vibrates for it, up to a second after the Home Screen is there: none of that.
                    // play() drains and discards records until the Home Screen guard opens, then
                    // starts detection fresh on that same connection.
                    if (peer.getPeerCredentials().getUid() == android.os.Process.myUid())
                        play(peer.getFileDescriptor());
                } catch (ErrnoException | IOException e) {  // this connection's: the next may do
                    Log.w(TAG, "haptic link", e);
                } finally {
                    synchronized (this) { current = null; }
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "haptic link closed", e);
        } finally {
            try { listener.close(); } catch (IOException ignored) { }
            try { bound.close(); } catch (IOException ignored) { }
        }
    }

    /** One connection's haptics, until it ends. Records arriving before the Home Screen
     *  guard opens are read and discarded as they come (never queued for playback), and
     *  detection starts fresh from the first record after the guard; a 30 s deadline stops
     *  a boot that never reaches the guard from pinning this thread on the connection. */
    private void play(FileDescriptor fd) throws ErrnoException {
        HapticDetector detector = null;
        long deadline = System.currentTimeMillis() + 30_000;
        byte[] record = new byte[1 << 14];  // an IO cycle is 256 samples, 4096 at most
        StructPollfd poll = new StructPollfd();
        poll.fd = fd;
        poll.events = (short) OsConstants.POLLIN;
        try {
            while (!closed) {
                if (detector == null) {
                    if (HomeReady.isSince(app, STARTED_MS))
                        detector = new HapticDetector(RATE, sink);
                    else if (System.currentTimeMillis() > deadline) return;
                }
                int timeout = detector != null ? (detector.active() ? STOPPED_MS : -1) : 200;
                if (Os.poll(new StructPollfd[] {poll}, timeout) == 0) {
                    if (detector != null) detector.end();
                    continue;
                }
                int n = Os.read(fd, record, 0, record.length);
                if (n <= 0) return;
                // A record read while the guard was still closed may already postdate
                // readiness (the poll above spanned it): start detection on it instead
                // of discarding the first post-guard record.
                if (detector == null && HomeReady.isSince(app, STARTED_MS))
                    detector = new HapticDetector(RATE, sink);
                if (detector != null) detector.feed(record, n);
            }
        } catch (java.io.InterruptedIOException e) {
            // The connection ends with it.
        } finally {
            if (detector != null) detector.end();
        }
    }

    // Use one queue for taps and both edges of a vibration. A falling audio delay must
    // never let a stop overtake its start. Equal deadlines run in insertion order.
    static final class DelayedSink implements HapticDetector.Sink, Closeable {
        private HapticDetector.Sink target;  // guarded by this
        private final IntSupplier delayMs;
        private final HandlerThread thread = new HandlerThread("haptic-sync");
        private final Handler handler;
        private long lastDeadline;
        private long sustainDelay = -1;
        private boolean closed;

        DelayedSink(java.util.function.Supplier<HapticDetector.Sink> factory, IntSupplier delayMs) {
            this.delayMs = delayMs;
            thread.start();
            handler = new Handler(thread.getLooper());
            // Probe the vibrator on the playback queue, before the first event.
            // Do not hold the monitor over Binder calls: close() can race startup.
            handler.post(() -> {
                HapticDetector.Sink ready;
                try {
                    ready = factory.get();
                } catch (RuntimeException e) {
                    Log.w(TAG, "cannot initialize haptics", e);
                    return;
                }
                synchronized (this) {
                    if (!closed) target = ready;
                }
            });
        }

        private synchronized void dispatch(Runnable action, boolean sustain) {
            if (closed) return;
            long now = SystemClock.uptimeMillis();
            long delay = sustain && sustainDelay >= 0 ? sustainDelay : delayMs.getAsInt();
            lastDeadline = Math.max(lastDeadline, now + delay);
            // A vibration can outlast its sound. Keep the start's effective offset
            // through all strength changes and the end, even when audio goes idle.
            if (sustain && sustainDelay < 0) sustainDelay = lastDeadline - now;
            handler.postAtTime(() -> {
                synchronized (this) {
                    if (!closed && target != null) action.run();
                }
            }, lastDeadline);
        }

        @Override
        public void tap(float strength, float hz) {
            dispatch(() -> target.tap(strength, hz), false);
        }

        @Override
        public void sustain(float strength, float hz) {
            dispatch(() -> target.sustain(strength, hz), true);
        }

        @Override
        public synchronized void sustainEnd() {
            dispatch(() -> target.sustainEnd(), true);
            sustainDelay = -1;
        }

        @Override
        public synchronized void close() {
            closed = true;
            thread.quit();
            if (target != null) target.sustainEnd();
        }
    }
}
