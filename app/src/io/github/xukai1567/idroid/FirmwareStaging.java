// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

import static java.nio.file.FileVisitResult.CONTINUE;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The unpublished installation, separate from both the installed root and the download. */
final class FirmwareStaging {
    static File dir(File home) {
        return new File(home, "root.new");
    }

    static boolean exists(File home) {
        return Files.isDirectory(home.toPath(), NOFOLLOW_LINKS)
                && Files.isDirectory(dir(home).toPath(), NOFOLLOW_LINKS);
    }

    static void clear(File home) throws IOException {
        if (!exists(home)) throw new IOException("No staging directory");
        // 只清理解包目录。固件内的符号链接只删除链接本身，中断后可再次清理。
        Files.walkFileTree(dir(home).toPath(), new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(dir);
                return CONTINUE;
            }
        });
    }
}
