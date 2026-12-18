// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.content.Context;
import android.net.Uri;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.FileDescriptor;
import java.util.UUID;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;

/**
 * The downloaded firmware made into the root iOS boots: libfwprep.so (tools/fwprep, a
 * program named as a library like ikernel) decrypts the two images as it reads them,
 * unpacks them, prepares the shared cache, writes the IOKit registry and makes the Data
 * volume, in files/root.new; that becomes files/root when it is all there. An install
 * that stops part way starts over. Run by DownloadService after the download.
 */
final class FirmwareInstall {
    private static final String TAG = "iDroid";

    /**
     * The steps fwprep reports, with their weight in the whole (bytes it writes, or the
     * like): the System volume and the cryptex are what take the time. The two sizes are
     * the firmware's (Device.installWeights).
     */
    private static final String[] STEPS = {"system", "cryptex", "cache", "registry", "data"};
    /** The weights of the install under way, or of the last: the Device's (a watch has no cryptex step). */
    private static volatile long[] weights = Device.PHONE.installWeights;

    static long total() {
        long t = 0;
        for (long w : weights) t += w;
        return t;
    }

    enum Phase { IDLE, RUNNING, DONE, FAILED }

    static final class Status {
        volatile Phase phase = Phase.IDLE;
        volatile int step = -1;     // index in STEPS
        volatile long done;         // in total()'s units
        volatile long startedAt;    // System.nanoTime()
        volatile String error;
    }

    static final Status status = new Status();

    private final Context context;
    private final Uri local;
    private volatile Process process;
    private volatile boolean stopped;

    FirmwareInstall(Context c) {
        this(c, null);
    }

    FirmwareInstall(Context c, Uri local) {
        context = c.getApplicationContext();
        this.local = local;
    }

    static File staging(Context c) {
        return FirmwareStaging.dir(Kernel.home(c));
    }

    /** The step under way, as its name in fwprep's terms, or null. */
    static String stepName() {
        int s = status.step;
        return s >= 0 && s < STEPS.length ? STEPS[s] : null;
    }

    static String progressDetail(Context c) {
        if (status.phase == Phase.RUNNING) {
            long done = status.done, total = total();
            double elapsed = (System.nanoTime() - status.startedAt) / 1e9;
            if (elapsed >= 10 && done > 0 && done >= total / 100.0 && done < total) {
                // Use the average since the start because fwprep reports progress unevenly.
                double left = elapsed * (total - done) / done;
                if (left <= 24 * 60 * 60)
                    return c.getString(R.string.time_left, Setup.duration(c, (long) left));
            }
        }
        return c.getString(R.string.install_keep_open);
    }

    void stop() {
        stopped = true;
        Process p = process;
        if (p != null) p.destroyForcibly();
    }

    /** Runs the install to its end; returns whether the root is in place. */
    boolean run() {
        final Device device = Device.current(context);
        final long[] WEIGHTS = weights = device.installWeights;
        status.step = -1;
        status.done = 0;
        status.startedAt = System.nanoTime();
        status.error = null;
        status.phase = Phase.RUNNING;
        File home = Kernel.home(context), root = new File(home, "root"), staging = staging(context);
        String libs = context.getApplicationInfo().nativeLibraryDir;
        String lastError = null;
        File socketPath = local == null ? null : new File(home, "ipsw-" + UUID.randomUUID().toString().substring(0, 12) + ".sock");
        try (ParcelFileDescriptor fd = local == null ? null : context.getContentResolver().openFileDescriptor(local, "r")) {
            if (local != null && fd == null) throw new IOException("Cannot open local IPSW");
            ProcessBuilder b = new ProcessBuilder(libs + "/libfwprep.so", "install",
                    "-firmware", FirmwareDownload.dir(context).getPath(),
                    "-root", staging.getPath(),
                    "-ikernel", libs + "/libikernel.so",
                    "-device", device.model)
                    .directory(home)
                    .redirectError(new File(home, "fwprep.log"));
            if (fd != null) {
                try { Os.lseek(fd.getFileDescriptor(), 0, OsConstants.SEEK_SET); }
                catch (android.system.ErrnoException e) { throw new IOException("Select a local, seekable IPSW file", e); }
                b.command().add("-local-ipsw");
                b.command().add("-local-ipsw-socket");
                b.command().add(socketPath.getAbsolutePath());
            }
            process = b.start();
            if (stopped) process.destroyForcibly();
            if (fd != null && !stopped) sendFirmwareFd(socketPath, fd);
            long base = 0;
            boolean finished = false;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                for (String line; (line = r.readLine()) != null; ) {
                    String[] w = line.split(" ", 3);
                    if (w[0].equals("step") && w.length > 1) {
                        if (status.step >= 0) base += WEIGHTS[status.step];
                        status.step = indexOf(w[1]);
                        if (w[1].equals("done")) finished = true;
                        status.done = base;
                    } else if (w[0].equals("progress") && w.length > 2 && status.step >= 0) {
                        long a = Long.parseLong(w[1]), t = Long.parseLong(w[2].split(" ")[0]);
                        long weight = WEIGHTS[status.step];
                        // Unpacking reports bytes written (and files); the others "n of t".
                        long part = status.step <= 1 ? Math.min(a, weight) : (t > 0 ? (long) (weight * ((double) a / t)) : 0);
                        status.done = base + part;
                    } else if (w[0].equals("error")) {
                        lastError = line.substring(6);
                    }
                }
            }
            int exit = process.waitFor();
            if (stopped) {
                status.phase = Phase.IDLE;
                return false;
            }
            if (exit != 0 || !finished) throw new IOException(lastError != null ? lastError : "fwprep exited with " + exit);
            AndroidFolder.stop(device);
            if (root.exists() && !deleteTree(root)) throw new IOException("cannot remove the old " + root);
            if (!staging.renameTo(root)) throw new IOException("cannot rename " + staging);
            status.done = total();
            status.phase = Phase.DONE;
            Log.i(TAG, "firmware installed");
            return true;
        } catch (IOException | InterruptedException | RuntimeException e) {
            Log.e(TAG, "firmware install failed (files/fwprep.log)", e);
            String message = stopped ? null : integrityError(device, lastError);
            status.error = message != null ? message : context.getString(R.string.install_failed, e.getMessage());
            status.phase = stopped ? Phase.IDLE : Phase.FAILED;
            return false;
        } finally {
            Process p = process;
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
                try { p.waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            process = null;
            if (socketPath != null) socketPath.delete();
            if (local != null)
                new File(FirmwareDownload.dir(context), device.deviceTree() + ".local").delete();
            // fwprep starts again from an empty staging, so what it unpacked is of no use once it
            // fails: free it, or the guide's storage check counts it against the retry.
            if (status.phase != Phase.DONE) deleteTree(staging);
        }
    }

    private String integrityError(Device device, String error) {
        if (error == null) return null;
        String[] causes = error.split(": ");
        for (int i = 0; i + 1 < causes.length; i++) {
            String cause = causes[i + 1];
            if (!(cause.startsWith("invalid ") && (cause.endsWith(" HMAC") || cause.contains(" checksum")))
                    && !cause.startsWith("integrity check failed")) continue;
            for (String member : device.members) {
                if (!causes[i].equals(FirmwareDownload.file(context, member).getPath())) continue;
                // fwprep labels images from a local IPSW with the same path as downloaded images.
                if (local != null) return context.getString(R.string.install_corrupt_local);
                return FirmwareDownload.deleteMember(context, member)
                        ? context.getString(R.string.install_corrupt_download) : null;
            }
        }
        return null;
    }

    // SCM_RIGHTS transfers the already-authorized descriptor without reopening its path.
    private void sendFirmwareFd(File path, ParcelFileDescriptor fd) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        IOException last = null;
        while (!stopped && process.isAlive() && System.nanoTime() < deadline) {
            try (LocalSocket socket = new LocalSocket()) {
                try {
                    socket.connect(new LocalSocketAddress(path.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
                } catch (IOException e) {
                    last = e;
                    Thread.sleep(50);
                    continue;
                }
                if (socket.getPeerCredentials().getUid() != android.os.Process.myUid())
                    throw new IOException("Unexpected firmware socket peer");
                socket.setFileDescriptorsForSend(new FileDescriptor[]{fd.getFileDescriptor()});
                socket.getOutputStream().write(1);
                socket.getOutputStream().flush();
                return;
            }
        }
        throw new IOException("Firmware descriptor handoff failed", last);
    }

    private static int indexOf(String step) {
        for (int i = 0; i < STEPS.length; i++) if (STEPS[i].equals(step)) return i;
        return -1;
    }

    /** Deletes a file or a tree, not following links; also Kernel.finishDeleting's. */
    static boolean deleteTree(File f) {
        if (f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
            // A directory iOS made read-only in a root that booted: the app owns it all the same.
            if (!f.canWrite() || !f.canExecute() || !f.canRead()) {
                f.setReadable(true, true);
                f.setWritable(true, true);
                f.setExecutable(true, true);
            }
            File[] all = f.listFiles();
            if (all != null) for (File c : all) deleteTree(c);
        }
        return f.delete() || !f.exists();
    }
}
