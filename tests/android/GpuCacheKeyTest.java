// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class GpuCacheKeyTest {
    private static void different(String key, File host, File bundle, String system) throws IOException {
        if (key.equals(GpuCacheKey.content(host, bundle, system))) throw new AssertionError("stale cache");
    }

    public static void main(String[] args) throws IOException {
        Path root = Files.createTempDirectory("gpu-key");
        Path libs = Files.createDirectory(root.resolve("lib"));
        File host = libs.resolve("libgpuhost.so").toFile();
        File bundle = root.resolve("reims-graphics").toFile();
        Path compiler = libs.resolve("libreims_vgpu_compile.so");
        Path driver = libs.resolve("libvulkan_freedreno.so");
        try {
            Files.write(host.toPath(), new byte[]{1});
            Files.write(compiler, new byte[]{2});
            Files.write(bundle.toPath(), new byte[]{3});
            String key = GpuCacheKey.content(host, bundle, "os");
            Files.setLastModifiedTime(host.toPath(), java.nio.file.attribute.FileTime.fromMillis(10000));
            if (!key.equals(GpuCacheKey.content(host, bundle, "os"))) throw new AssertionError("mtime");
            different(key, host, bundle, "ota");
            Files.write(driver, new byte[]{4});
            different(key, host, bundle, "os");
            Files.delete(driver);
            Files.write(compiler, new byte[]{5});
            different(key, host, bundle, "os");
            Files.write(compiler, new byte[]{2});
            Files.write(bundle.toPath(), new byte[]{6});
            different(key, host, bundle, "os");
            Files.delete(bundle.toPath());
            try {
                GpuCacheKey.content(host, bundle, "os");
                throw new AssertionError("missing bundle accepted");
            } catch (IOException expected) { }
        } finally {
            Files.deleteIfExists(bundle.toPath());
            Files.deleteIfExists(compiler);
            Files.deleteIfExists(driver);
            Files.deleteIfExists(host.toPath());
            Files.deleteIfExists(libs);
            Files.deleteIfExists(root);
        }
    }
}
