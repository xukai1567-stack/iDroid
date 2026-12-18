// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class IpaSpaceTest {
    private interface Work { void run() throws IOException; }

    private static void rejected(Work work, long expected) throws IOException {
        try {
            work.run();
            throw new AssertionError("Insufficient storage accepted");
        } catch (IpaSpace.Full e) {
            if (e.needed != expected || (expected >= 0 && e.needed <= e.free)) throw new AssertionError(e);
        }
    }

    public static void main(String[] args) throws IOException {
        File ipa = File.createTempFile("ipa-space", ".ipa");
        long reserve = IpaSpace.RESERVE;
        long[] available = {reserve + (1 << 20)};
        IpaSpace space = new IpaSpace(() -> available[0]);
        try {
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(ipa.toPath()))) {
                zip.putNextEntry(new ZipEntry("Payload/App.app/large"));
                zip.write(new byte[2 << 20]);
                zip.putNextEntry(new ZipEntry("././Payload/App.app/small"));
                zip.write(new byte[10]);
                // Installer skips AppleDouble files even in a mixed-prefix archive.
                zip.putNextEntry(new ZipEntry("Payload/._App.app"));
                zip.write(new byte[1024]);
                zip.putNextEntry(new ZipEntry("./Payload/App.app/._small"));
                zip.write(new byte[4096]);
                zip.putNextEntry(new ZipEntry("Payload/App.app/file._data"));
                zip.write(new byte[3]);
                zip.putNextEntry(new ZipEntry("Other/ignored"));
                zip.write(new byte[5000]);
            }
            long bytes = IpaSpace.payloadBytes(ipa);
            if (bytes != (2 << 20) + 13) throw new AssertionError("payload bytes: " + bytes);
            if (ipa.length() * 2 > available[0]) throw new AssertionError();
            rejected(() -> space.check(bytes), reserve + bytes);
            rejected(() -> space.check(Long.MAX_VALUE), Long.MAX_VALUE);
            available[0] = reserve + bytes;
            space.check(bytes);
        } finally {
            Files.delete(ipa.toPath());
        }

        // A provider with no size, or another job using the remaining space.
        space.check(0);
        for (int i = 0; i < 16; i++) space.beforeWrite(65536);
        available[0] = reserve + 1024;
        rejected(() -> space.beforeWrite(65536), -1);
        space.check(0);
        for (int i = 0; i < 127; i++) space.entry();
        available[0] = reserve - 1;
        rejected(space::entry, -1);
        rejected(() -> space.check(0), -1);
        available[0] = reserve + 65536;
        space.check(0);
        space.beforeWrite(65536);
        System.out.println("IpaSpaceTest passed");
    }
}
