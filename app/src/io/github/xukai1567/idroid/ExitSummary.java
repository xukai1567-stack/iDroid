// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/** Only the index into exit_categories survives. Never store the original log line. */
final class ExitSummary {
    static int category(String line) {
        if (line == null) return 0;
        if (line.contains("guest breakpoint")) return 1;
        if (line.contains("panic")) return 2;
        if (line.contains("abort")) return 3;
        if (line.contains("exits, status")) return 4;
        return 0;
    }
}
