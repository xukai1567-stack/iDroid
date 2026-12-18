// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.content.Context;
import android.os.FileObserver;
import android.util.Log;

import java.io.File;

/** The iOS UI publishes a complete file after confirmation and follows its UUID in install-jobs. */
final class GuestShare {
    private final Context app;
    private final InstallJobs store;
    private FileObserver observer;

    GuestShare(Context context, File home) {
        app = context.getApplicationContext();
        store = new InstallJobs(home);
    }

    @SuppressWarnings("deprecation")
    synchronized void start() {
        if (observer != null) return;
        File dir = store.shares;
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.e("iDroid", "Cannot create guest share directory");
            return;
        }
        observer = new FileObserver(dir.getPath(), FileObserver.MOVED_TO) {
            @Override public void onEvent(int event, String path) {
                if (path != null) claim(path);
            }
        };
        observer.startWatching();
        for (File folder : new File[]{store.pendingShares, dir}) {
            String[] pending = folder.list();
            if (pending != null) for (String key : pending) claim(key);
        }
    }

    synchronized void stop() {
        if (observer != null) observer.stopWatching();
        observer = null;
    }

    private synchronized void claim(String key) {
        if (observer != null && key.startsWith("install-")) Installer.shared(app, store, key);
    }
}
