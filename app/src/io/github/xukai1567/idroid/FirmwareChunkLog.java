// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Open the existing chunk list for another round of concurrent downloads. */
final class FirmwareChunkLog {
    static FileOutputStream append(File list) throws IOException {
        // chunksGot ignores an unfinished line. Discard it before the workers start:
        // a torn "1" followed by "2\n" would otherwise mark chunk 12 complete.
        try (RandomAccessFile log = new RandomAccessFile(list, "rw")) {
            long end = log.length();
            while (end > 0) {
                log.seek(end - 1);
                if (log.read() == '\n') break;
                end--;
            }
            if (end != log.length()) {
                log.setLength(end);
                log.getFD().sync();
            }
        }
        return new FileOutputStream(list, true);
    }
}
