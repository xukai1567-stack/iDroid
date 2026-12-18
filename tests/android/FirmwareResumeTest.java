// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

/** Run with app_process and the panel classes. No server or firmware needed. */
public final class FirmwareResumeTest {
    private static final class EmptyPrefs implements SharedPreferences {
        @Override public Map<String, ?> getAll() { return null; }
        @Override public String getString(String key, String def) { return def; }
        @Override public Set<String> getStringSet(String key, Set<String> def) { return def; }
        @Override public int getInt(String key, int def) { return def; }
        @Override public long getLong(String key, long def) { return def; }
        @Override public float getFloat(String key, float def) { return def; }
        @Override public boolean getBoolean(String key, boolean def) { return def; }
        @Override public boolean contains(String key) { return false; }
        @Override public Editor edit() { throw new UnsupportedOperationException(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws IOException {
        File home = Files.createTempDirectory("resume").toFile();
        Context context = new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return home; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return new EmptyPrefs();
            }
        };
        File dir = FirmwareDownload.dir(context);
        check(dir.mkdir());
        FirmwareDownload.Member member = new FirmwareDownload.Member();
        member.name = "sample";
        member.method = 8;
        member.size = 1;
        File whole = new File(dir, member.name);
        File part = new File(dir, "sample.part");
        File list = new File(dir, "sample.part.chunks");
        File output = new File(dir, "sample.part.inflated");
        File other = new File(dir, "complete");
        check(other.createNewFile());
        // Raw DEFLATE stored block, one byte 'a'.
        byte[] valid = {1, 1, 0, -2, -1, 97};
        try {
            // An interrupted write left a shorter part than the progress log says.
            // Pausing after re-extension must not let stale records come back next time.
            member.compressedSize = valid.length;
            Files.write(part.toPath(), Arrays.copyOf(valid, 3));
            Files.write(list.toPath(), new byte[]{'0', '\n'});
            for (int attempt = 0; attempt < 2; attempt++) {
                FirmwareDownload resume = new FirmwareDownload(context);
                resume.stop();
                try {
                    resume.fetch(member);
                    throw new AssertionError("published truncated input");
                } catch (IOException expected) {
                    check(part.length() == valid.length);
                    check(Arrays.equals(Files.readAllBytes(list.toPath()), new byte[]{'0', '+', '3', '\n'}));
                }
            }
            // Invalid block type, truncated input, short and long output, wrong CRC.
            for (byte[] data : new byte[][]{{7, 0}, {1, 0}, {3, 0}, {1, 2, 0, -3, -1, 97, 98}, valid}) {
                member.compressedSize = data.length;
                Files.write(part.toPath(), data);
                Files.write(list.toPath(), new byte[]{'0', '\n'});
                try {
                    new FirmwareDownload(context).fetch(member);
                    throw new AssertionError("accepted invalid data");
                } catch (IOException expected) {
                    check(!part.exists() && !list.exists() && !output.exists());
                    check(other.exists() && !whole.exists());
                }
            }

            CRC32 crc = new CRC32();
            crc.update(97);
            member.crc = crc.getValue();
            Files.write(part.toPath(), valid);
            Files.write(list.toPath(), new byte[]{'0', '\n'});
            // A directory in the output slot makes opening it for writing fail.
            check(output.mkdir());
            try {
                new FirmwareDownload(context).fetch(member);
                throw new AssertionError("published without writing output");
            } catch (IOException expected) {
                check(part.exists() && list.exists() && !whole.exists());
            }
            FirmwareDownload paused = new FirmwareDownload(context);
            paused.stop();
            try {
                paused.fetch(member);
                throw new AssertionError("published while paused");
            } catch (IOException expected) {
                check(part.exists() && list.exists() && !output.exists());
            }
            new FirmwareDownload(context).fetch(member);
            check(Arrays.equals(Files.readAllBytes(whole.toPath()), new byte[]{97}));
            check(!part.exists() && !list.exists() && other.exists());
            System.out.println("FirmwareResumeTest passed");
        } finally {
            for (File f : new File[]{whole, part, list, output, other, dir, home}) f.delete();
        }
    }
}
