// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.app.Activity;
import android.content.Context;

/**
 * The firmware download connection count as the Settings and the guide's download step
 * show it: one preference, one chooser.
 */
final class FirmwareConnectionChooser {
    private FirmwareConnectionChooser() { }

    static int get(Context c) {
        return FirmwareConnections.sanitize(c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getInt(FirmwareConnections.KEY, FirmwareConnections.DEFAULT));
    }

    static String label(Context c, int count) {
        count = FirmwareConnections.sanitize(count);
        return count == 1 ? c.getString(R.string.settings_download_connections_one)
                : c.getString(R.string.settings_download_connections_many, count);
    }

    static void show(Activity a, Ui ui, Runnable changed) {
        int current = get(a);
        int[] choices = FirmwareConnections.CHOICES;
        String[] labels = new String[choices.length];
        int checked = 0;
        for (int i = 0; i < choices.length; i++) {
            labels[i] = label(a, choices[i]);
            if (choices[i] == current) checked = i;
        }
        ui.choose(a.getString(R.string.settings_download_connections), labels, checked, which -> {
            a.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                    .putInt(FirmwareConnections.KEY, choices[which]).apply();
            changed.run();
        });
    }
}
