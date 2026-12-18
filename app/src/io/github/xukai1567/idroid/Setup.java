// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What the first-run guide (SetupActivity) checks, and what it remembers: whether this
 * device can run iOS at all, whether Android would stop iOS's processes, and whether the
 * guide has been gone through.
 */
final class Setup {
    private static final String PREFS = "setup";
    private static final String DONE = "done", PHANTOM_ADB = "phantom-adb";

    /**
     * Free storage the whole installation needs, measured where the firmware goes: the
     * download, the images it holds and the files unpacked from them, at the most at once.
     */
    static long storageNeededWhole(Context c) {
        return Device.current(c).storageNeeded;
    }

    /** From an IPSW already on the phone: the same, less the download, which is read in place. */
    static long storageNeededLocal(Context c) {
        return storageNeededWhole(c) - FirmwareDownload.total(c);
    }

    /** The processor's features ikernel needs (README): LSE atomics. */
    private static final String[] CPU_REQUIRED = {"atomics"};
    /** Those it can do without: rewritten in the shared cache, the rest done in software. */
    private static final String[] CPU_EMULATED = {"lrcpc", "jscvt", "paca", "pacg", "sha3"};

    private Setup() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static File macGuideSeenFile(Context c) {
        return new File(Kernel.home(c), "mac-guide-seen");
    }

    /** True on the first launch of a newly installed macOS root until its login instructions are shown. */
    static boolean needsMacGuide(Context c) {
        return Device.current(c) == Device.MAC && Kernel.hasFirmware(c) && !macGuideSeenFile(c).exists();
    }

    /**
     * Should the app open the guide instead of booting? Not where a computer set the device
     * up (scripts/demo.sh, which leaves `setup-by-script` beside the root): it did what the
     * guide does, and the scripts that open the app expect iOS.
     */
    static boolean needed(Context c) {
        if (!Kernel.hasFirmware(c)) return true;
        if (new File(Kernel.home(c), "setup-by-script").exists()) return false;
        if (needsMacGuide(c)) return true;
        return !prefs(c).getBoolean(DONE, false) || phantom(c) == Phantom.ON;
    }

    static void markDone(Context c) {
        prefs(c).edit().putBoolean(DONE, true).apply();
        if (Device.current(c) == Device.MAC) {
            try {
                macGuideSeenFile(c).createNewFile();
            } catch (IOException ignored) { }
        }
    }

    /**
     * The first boot of a Data volume builds the LaunchServices database and Home Screen
     * layout. SpringBoard writes IconState.plist once it reaches the Home Screen.
     */
    static boolean firstBoot(Context c) {
        if (!Device.current(c).ios()) return false;  // no SpringBoard, and no such wait
        return !new File(Kernel.home(c), "root/private/var/mobile/Library/SpringBoard/IconState.plist").exists();
    }

    // ---- the device ----

    static final class CpuCheck {
        /** null where every required feature is there; else the missing ones, or "" for a processor not 64-bit ARM. */
        final String missingRequired;
        /** The features done without, or null. */
        final String emulated;
        /** Whether key control is needed. Null if the CPU features could not be read. */
        final Boolean pauth;

        CpuCheck(String missingRequired, String emulated, Boolean pauth) {
            this.missingRequired = missingRequired;
            this.emulated = emulated;
            this.pauth = pauth;
        }
    }

    static CpuCheck checkCpu() {
        boolean arm64 = false;
        for (String abi : Build.SUPPORTED_64_BIT_ABIS) arm64 |= abi.equals("arm64-v8a");
        if (!arm64) return new CpuCheck("", null, true);
        List<String> have = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.startsWith("Features")) continue;
                for (String f : line.substring(line.indexOf(':') + 1).trim().split("\\s+")) have.add(f);
                break;
            }
        } catch (IOException e) {
            return new CpuCheck(null, null, null);  // unknown: do not assume PAuth
        }
        if (have.isEmpty()) return new CpuCheck(null, null, null);
        return new CpuCheck(missingFeatures(have, CPU_REQUIRED), missingFeatures(have, CPU_EMULATED),
                have.contains("paca"));
    }

    private static String missingFeatures(List<String> have, String[] features) {
        StringBuilder missing = new StringBuilder();
        for (String f : features)
            if (!have.contains(f)) missing.append(missing.length() > 0 ? ", " : "").append(f);
        return missing.length() > 0 ? missing.toString() : null;
    }

    static String kernelRelease() {
        return Os.uname().release;
    }

    /**
     * Without PAuth, 4.19 has MAP_FIXED_NOREPLACE and ikernel can run without pidfds.
     * Otherwise the kernel needs PAC key control. When CPU features are unknown, use
     * the upstream version as the fallback if the probe fails.
     */
    static String kernelMinVersion(Boolean pauth) {
        return Boolean.FALSE.equals(pauth) ? "4.19" : "5.13";
    }

    static boolean kernelOk(Boolean pauth) {
        if (Boolean.FALSE.equals(pauth)) return kernelVersionOk(kernelRelease(), 4, 19);
        // 5.13+, or a kernel with the prctl backported (Android 5.10 GKI). No key is
        // selected, so this process's key state does not change.
        try {
            Os.prctl(60 /* PR_PAC_SET_ENABLED_KEYS */, 0, 0, 0, 0);
            return true;
        } catch (ErrnoException e) {
            // Where the features could not be read, a failed probe is not proof of a PAuth
            // CPU: a non-PAuth 5.13 kernel passes this probe with EINVAL too. Keep the
            // version fallback there; a known-PAuth CPU with no prctl is a real failure.
            return pauth == null && kernelVersionOk(kernelRelease(), 5, 13);
        }
    }

    static boolean kernelVersionOk(String release, int minMajor, int minMinor) {
        String[] v = release.split("[.-]");
        try {
            int major = Integer.parseInt(v[0]), minor = Integer.parseInt(v[1]);
            return major > minMajor || (major == minMajor && minor >= minMinor);
        } catch (RuntimeException e) {
            return true;
        }
    }

    static long totalMemory(Context c) {
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(m);
        return m.totalMem;
    }

    static long freeStorage(Context c) {
        return new StatFs(Kernel.home(c).getPath()).getAvailableBytes();
    }

    /**
     * Free storage still needed to download and install the firmware: storageNeededWhole less
     * what is already in the firmware directory, floored at storageNeededLocal for unpacking.
     */
    static long storageNeeded(Context c) {
        long have = Math.max(0L, Math.min(FirmwareDownload.have(c), FirmwareDownload.total(c)));
        return storageNeededWhole(c) - have;
    }

    /** For testing the guide on a device without the room: a file `setup-ignore-space` beside the root. */
    static boolean storageOk(Context c) {
        return storageOk(c, storageNeeded(c));
    }

    /** Room to install from an IPSW on the phone (storageNeededLocal). */
    static boolean storageOkLocal(Context c) {
        return storageOk(c, storageNeededLocal(c));
    }

    private static boolean storageOk(Context c, long needed) {
        return Kernel.hasFirmware(c) || freeStorage(c) >= needed
                || new File(Kernel.home(c), "setup-ignore-space").exists();
    }

    // ---- what would stop iOS ----

    enum Phantom {
        /** Android before 12: no limit. */
        NONE,
        /** The limit's monitor is off (Developer options, or `settings put`). */
        OFF,
        /** The user lifted the limit with ADB (device_config, which an app cannot read). */
        ADB,
        ON
    }

    /**
     * Android 12 on stops an app's child processes beyond 32 ("phantom processes"), while its
     * feature flag settings_enable_monitor_phantom_procs is on. The flag is read as Android's
     * FeatureFlagUtils reads it: the global setting, else the property Developer options'
     * switch ("Disable child process restrictions", Android 14) writes, else on. The limit
     * itself (device_config activity_manager max_phantom_processes, what scripts/demo.sh
     * raises) cannot be read by an app: the user tells.
     */
    static Phantom phantom(Context c) {
        if (Build.VERSION.SDK_INT < 31) return Phantom.NONE;
        final String flag = "settings_enable_monitor_phantom_procs";
        String v = null;
        try {
            v = Settings.Global.getString(c.getContentResolver(), flag);
        } catch (RuntimeException e) {
            // not readable by this app
        }
        if (v == null || v.isEmpty()) v = property("persist.sys.fflag.override." + flag);
        if (!flagOn(v)) return Phantom.OFF;
        return prefs(c).getBoolean(PHANTOM_ADB, false) ? Phantom.ADB : Phantom.ON;
    }

    /**
     * A feature flag as Android's FeatureFlagUtils reads it: set, it is on only if it says
     * "true" (any case); unset, it is the flag's default, and the phantom monitor's is on.
     * So "0" - which some ROMs' settings and ADB recipes write - is off, as Android takes it.
     */
    private static boolean flagOn(String v) {
        return v == null || v.isEmpty() || Boolean.parseBoolean(v);
    }

    static void phantomLiftedWithAdb(Context c) {
        prefs(c).edit().putBoolean(PHANTOM_ADB, true).apply();
    }

    /** What the user runs on a computer to lift the limit (scripts/demo.sh does the same). */
    static final String PHANTOM_ADB_COMMANDS =
            "adb shell device_config set_sync_disabled_for_tests persistent\n"
            + "adb shell device_config put activity_manager max_phantom_processes 2147483647\n"
            + "adb shell settings put global settings_enable_monitor_phantom_procs false";

    /** Developer options are on (the switch to lift the limit is among them). */
    static boolean developerOptions(Context c) {
        return Settings.Global.getInt(c.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0;
    }

    static boolean batteryUnrestricted(Context c) {
        return c.getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(c.getPackageName());
    }

    private static String property(String name) {
        try {
            Process p = new ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = r.readLine();
                return line == null ? null : line.trim();
            } finally {
                p.destroy();
            }
        } catch (IOException e) {
            return null;
        }
    }

    // ---- words ----

    /** In decimal units, as Android's own storage settings count. */
    static String bytes(long n) {
        if (n >= 1_000_000_000L) return String.format(Locale.ROOT, "%.1f GB", n / 1e9);
        if (n >= 1_000_000L) return String.format(Locale.ROOT, "%.0f MB", n / 1e6);
        return String.format(Locale.ROOT, "%.0f KB", n / 1e3);
    }

    static String duration(Context c, long seconds) {
        if (seconds < 60) return c.getString(R.string.seconds);
        long minutes = (seconds + 59) / 60;
        if (minutes < 60) return c.getString(R.string.minutes, (int) minutes);
        return c.getString(R.string.hours_minutes, (int) (minutes / 60), (int) (minutes % 60));
    }
}
