// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

/** One byte per guest check, in order: en0, DNS, HTTPS. Older helpers stop at a failed lookup. */
final class NetworkReport {
    static boolean complete(byte[] codes, int n) {
        return n == 3 || (n == 2 && (codes[1] == '-' || codes[1] == 'T')) || (n == 1 && codes[0] == 'B');
    }

    // After the deadline only the unfinished stage timed out. Never infer a pass from Android.
    static String stages(String codes) {
        if (!codes.matches("[+-](?:[-T]|[+D][+HTS-]?)?")) return null;
        if (codes.length() == 1) return codes + "T?";
        boolean lookupFailed = codes.charAt(1) == 'D';
        if (codes.length() == 2) codes += lookupFailed || codes.charAt(1) == '+' ? "T" : "?";
        return codes.replace('D', '-');
    }
}
