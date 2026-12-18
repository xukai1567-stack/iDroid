// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.app.Activity;
import android.content.SharedPreferences;
import android.view.Window;
import android.view.WindowManager;
import android.widget.SeekBar;
import android.widget.Switch;

/** Overrides only the panel's own window. No WRITE_SETTINGS or global changes. */
final class WindowBrightness {
    static final String GUEST = "windowBrightnessGuest";
    private static final String KEY = "windowBrightness";

    private static final String FOLLOW = "windowBrightnessFollowSystem";

    private static SharedPreferences prefs(Activity a) {
        return a.getSharedPreferences("panel", Activity.MODE_PRIVATE);
    }

    private static void set(Window w, int value) {
        WindowManager.LayoutParams p = w.getAttributes();
        float level = value < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                : Math.max(.04f, value / 100f);
        if (p.screenBrightness == level) return;
        p.screenBrightness = level;
        w.setAttributes(p);
    }

    private static boolean followsSystem(SharedPreferences prefs) {
        // 兼容旧版仅保存自定义亮度的配置。
        return prefs.getBoolean(FOLLOW, !prefs.contains(KEY));
    }

    static void apply(Activity a, int guest) {
        if (guest >= 0 && prefs(a).getBoolean(GUEST, false) && Device.current(a) == Device.PHONE)
            set(a.getWindow(), guest);
        else apply(a);
    }

    static void apply(Activity a) {
        SharedPreferences p = prefs(a);
        set(a.getWindow(), followsSystem(p) ? -1 : p.getInt(KEY, 50));
    }

    static Switch controls(Activity a, Window overlay, SeekBar bar) {
        SharedPreferences p = prefs(a);
        bar.setContentDescription(a.getString(R.string.panel_brightness));
        bar.setMax(100);
        Switch follow = new Switch(bar.getContext()) {
            @Override
            public void onWindowFocusChanged(boolean focused) {
                super.onWindowFocusChanged(focused);
                if (focused) refresh(a, overlay, this, bar);
            }
        };
        follow.setText(R.string.panel_brightness_follow);
        follow.setOnCheckedChangeListener((button, checked) -> {
            if (checked == followsSystem(p)) return; // refresh() restores the saved state
            p.edit().putBoolean(FOLLOW, checked).apply();
            refresh(a, overlay, follow, bar);
        });
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar view, int value, boolean user) {
                if (!user || followsSystem(p)) return;
                p.edit().putInt(KEY, value).apply();
                set(a.getWindow(), value);
                if (overlay != null) set(overlay, value);
            }
            public void onStartTrackingTouch(SeekBar view) {}
            public void onStopTrackingTouch(SeekBar view) {}
        });
        refresh(a, overlay, follow, bar);
        return follow;
    }

    private static void refresh(Activity a, Window overlay, Switch follow, SeekBar bar) {
        SharedPreferences p = prefs(a);
        boolean system = followsSystem(p);
        int custom = p.getInt(KEY, 50);
        follow.setChecked(system);
        bar.setEnabled(!system);
        bar.setProgress(custom);
        set(a.getWindow(), system ? -1 : custom);
        if (overlay != null) set(overlay, system ? -1 : custom);
    }
}
