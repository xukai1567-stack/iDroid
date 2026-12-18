// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

/**
 * How many ranges of a firmware member are fetched at once. Apple's servers give one
 * connection only so much speed; a network where parallel range requests are throttled,
 * or a device that should not spend the battery on them, can choose fewer. The default
 * keeps the downloader's previous six ranges.
 */
final class FirmwareConnections {
    /** The preference key, in the app's panel preferences. */
    static final String KEY = "firmware-connections";
    static final int DEFAULT = 6;
    static final int[] CHOICES = {1, 2, 4, 6, 8};

    private FirmwareConnections() { }

    /** The chosen value if supported, else the default (also for an unset or corrupt one). */
    static int sanitize(int value) {
        for (int choice : CHOICES) if (choice == value) return value;
        return DEFAULT;
    }
}
