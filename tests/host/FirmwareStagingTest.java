// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public final class FirmwareStagingTest {
    private static void check(boolean ok, Path path) {
        if (!ok) throw new AssertionError(path);
    }

    private static void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[]{42});
    }

    private static void reject(Path home) {
        check(!FirmwareStaging.exists(home.toFile()), home);
        try {
            FirmwareStaging.clear(home.toFile());
            throw new AssertionError("Unexpected cleanup of " + home);
        } catch (IOException expected) { }
    }

    private static void links(Path dir) throws IOException {
        Path home = dir.resolve("links"), alias = dir.resolve("alias");
        Path staging = home.resolve("root.new"), target = dir.resolve("files/pad");
        write(target.resolve("root.new/keep"));
        Files.createDirectory(home);
        try {
            Files.createSymbolicLink(alias, target);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            System.out.println("SKIP symbolic links: " + e);
            return;
        }
        reject(alias);
        Files.createSymbolicLink(staging, target);
        reject(home);
        Files.delete(staging);
        Files.createDirectory(staging);
        Files.createSymbolicLink(staging.resolve("absolute"), target);
        Files.createSymbolicLink(staging.resolve("relative"), staging.relativize(target));
        Files.createSymbolicLink(staging.resolve("loop"), staging);
        FirmwareStaging.clear(home.toFile());
        check(Files.notExists(staging, NOFOLLOW_LINKS), staging);
        check(Files.exists(target.resolve("root.new/keep")), target);
    }

    private static void clean(Path path) throws IOException {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) clean(child);
            }
        }
        Files.deleteIfExists(path);
    }

    public static void main(String[] args) throws IOException {
        Path dir = Files.createTempDirectory("firmware-staging-test");
        try {
            Path phone = dir.resolve("files"), watch = phone.resolve("watch");
            Path[] kept = {phone.resolve("root/sbin/launchd"), phone.resolve("root/private/var/user"),
                    phone.resolve("firmware/image"), phone.resolve("firmware/system.part"),
                    phone.resolve("firmware/system.part.chunks"), phone.resolve("device"),
                    phone.resolve(".removing-system/root.new/old"), dir.resolve("Download/local.ipsw"),
                    watch.resolve("firmware/image.part"), watch.resolve("root/sbin/launchd")};
            for (Path file : kept) write(file);
            reject(phone);
            Path pending = watch.resolve("root.new/System/cache");
            write(pending);
            // Simulate an interrupted cleanup with an empty subtree and one remaining file.
            Path gone = phone.resolve("root.new/System/partial");
            write(gone);
            Files.delete(gone);
            write(phone.resolve("root.new/private/var/data"));
            check(FirmwareStaging.exists(phone.toFile()), phone);
            FirmwareStaging.clear(phone.toFile());
            check(Files.notExists(phone.resolve("root.new")), phone);
            check(Files.exists(pending), pending);
            reject(phone);
            FirmwareStaging.clear(watch.toFile());
            check(Files.notExists(watch.resolve("root.new")), watch);
            links(dir);
            for (Path file : kept) check(java.util.Arrays.equals(Files.readAllBytes(file), new byte[]{42}), file);
            System.out.println("FirmwareStagingTest passed");
        } finally {
            clean(dir);
        }
    }
}
