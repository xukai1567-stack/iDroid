// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

public final class FirmwareChunkLogTest {
    private static void resume(File list, String before, String next, String expected) throws Exception {
        Files.write(list.toPath(), before.getBytes(StandardCharsets.US_ASCII));
        try (OutputStream out = FirmwareChunkLog.append(list)) {
            out.write(next.getBytes(StandardCharsets.US_ASCII));
        }
        String actual = new String(Files.readAllBytes(list.toPath()), StandardCharsets.US_ASCII);
        if (!expected.equals(actual)) throw new AssertionError("after resume: " + actual);
    }

    public static void main(String[] args) throws Exception {
        File list = File.createTempFile("firmware", ".chunks");
        try {
            resume(list, "0\n1", "2\n", "0\n2\n");
            resume(list, "5\n3+40\n3+6", "7\n", "5\n3+40\n7\n");
            resume(list, "8+", "4+20\n", "4+20\n");
            resume(list, "1\n3+5\n", "3\n", "1\n3+5\n3\n");
            resume(list, "", "1\n", "1\n");
        } finally {
            Files.delete(list.toPath());
        }
        System.out.println("FirmwareChunkLogTest passed");
    }
}
