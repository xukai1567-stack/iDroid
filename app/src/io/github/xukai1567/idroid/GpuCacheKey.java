// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** Content identity across APK replacements. Ordinary boots use the cheap install stamp. */
final class GpuCacheKey {
    private GpuCacheKey() {}

    static String content(File host, File bundle, String system) throws IOException {
        // Include optional drivers, their helpers and the compiler, even if their names
        // change. The APK extracts its native libraries into this private directory.
        File[] libs = host.getParentFile().listFiles((dir, name) -> name.endsWith(".so"));
        if (libs == null || !host.isFile()) throw new IOException("Cannot enumerate GPU libraries");
        Arrays.sort(libs);
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[65536];
        hash.update(system.getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
        for (File lib : libs) add(hash, lib, buffer);
        add(hash, bundle, buffer);
        return java.util.Base64.getEncoder().encodeToString(hash.digest());
    }

    private static void add(MessageDigest hash, File file, byte[] buffer) throws IOException {
        long length = file.length();
        if (length == 0) throw new IOException("Empty GPU input: " + file);
        hash.update((file.getName() + "\0" + length + "\0").getBytes(StandardCharsets.UTF_8));
        try (FileInputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buffer)) != -1; ) {
                hash.update(buffer, 0, n);
                length -= n;
            }
        }
        if (length != 0) throw new IOException("GPU input changed: " + file);
    }
}
