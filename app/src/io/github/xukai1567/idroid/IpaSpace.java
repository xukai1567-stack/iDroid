// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.IOException;
import java.util.Enumeration;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** The inbox only receives Payload/. The source may be a one-shot stream with no known size. */
final class IpaSpace {
    static final long RESERVE = 8L << 20; // leave room for receipts and cleanup, even on a failed update
    private static final long INTERVAL = 1L << 20;
    private final LongSupplier available;
    private long remaining;
    private int entries;

    IpaSpace(LongSupplier available) {
        this.available = available;
    }

    static final class Full extends IOException {
        private static final long serialVersionUID = 1L;
        final long needed, free;

        Full(long bytes, long free, boolean knownPayload) {
            super("Insufficient storage to unpack IPA");
            // 流式解包只知道下一块的大小，不把它当作整个安装的空间需求。
            needed = knownPayload ? (bytes > Long.MAX_VALUE - RESERVE ? Long.MAX_VALUE : bytes + RESERVE) : -1;
            this.free = free;
        }
    }

    /** A lower bound from the central directory, when readable. Never buffer an entire IPA to obtain it. */
    static long payloadBytes(File file) {
        try (ZipFile archive = new ZipFile(file)) {
            Enumeration<? extends ZipEntry> it = archive.entries();
            long bytes = 0;
            while (it.hasMoreElements()) {
                ZipEntry e = it.nextElement();
                // Installer skips AppleDouble files before resolving payload paths.
                if (IpaPayload.sidecar(e.getName())) continue;
                int start = 0;
                while (e.getName().startsWith("./", start)) start += 2;
                if (e.isDirectory() || !e.getName().startsWith("Payload/", start)) continue;
                long size = e.getSize();
                if (size < 0) return 0;
                if (size > Long.MAX_VALUE - bytes) return Long.MAX_VALUE;
                bytes += size;
            }
            return bytes;
        } catch (IOException | RuntimeException unavailable) {
            return 0;  // some providers do not allow reopening a descriptor for random access
        }
    }

    void check(long bytes) throws Full {
        refresh(bytes, bytes > 0);
    }

    private void refresh(long bytes, boolean knownPayload) throws Full {
        long free = available.getAsLong();
        if (free < RESERVE || bytes > free - RESERVE) throw new Full(bytes, free, knownPayload);
        remaining = Math.min(INTERVAL, free - RESERVE);
        entries = 0;
    }

    void entry() throws Full {
        // 小文件、空目录也会占用磁盘块，不能只根据已写入的字节数复查。
        if (++entries >= 128) check(0);
    }

    void beforeWrite(int count) throws Full {
        if (remaining < count) refresh(count, false);
        remaining -= count;
    }
}
