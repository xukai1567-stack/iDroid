// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A local, on-demand summary of named crash_report lines (kernel/signals.cpp). */
final class AppCrashes {
    static final int LIMIT = 256 * 1024;
    static final int GROUPS = 12;

    static final class Entry {
        final boolean extension;
        final String process, signal;
        int count;

        Entry(boolean extension, String process, String signal) {
            this.extension = extension;
            this.process = process;
            this.signal = signal;
        }
    }

    private static final String WORD = "(?:0|0x[0-9a-f]{1,16})";
    private static final String UUID = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final String BUNDLE = "[^/\\p{Cntrl}]{1,128}";
    private static final Pattern CRASH = Pattern.compile(
            "ikernel: guest (fault|breakpoint \\(brk\\)|illegal instruction) \\("
            + "(?:/Applications|/System/Applications|/(?:private/)?var/containers/Bundle/Application/" + UUID + ")"
            + "/(" + BUNDLE + ")\\.app/(?:PlugIns/(" + BUNDLE + ")\\.appex/)?"
            + "([A-Za-z][A-Za-z0-9_ -]{0,63}) pid [1-9][0-9]{0,9}\\): signal (4|5|7|8|11)"
            + " code -?[0-9]{1,10} pc " + WORD + " lr " + WORD + " sp " + WORD + " fault " + WORD);
    private static final Pattern IDENTIFIER = Pattern.compile("0[xX]|[0-9]{7}|[0-9a-fA-F]{12}");

    // Linux signals at the point of the report, before trap::guest_crashed maps them to Darwin.
    private static String signal(String reason, String number) {
        if (reason.equals("breakpoint (brk)")) return number.equals("5") ? "SIGTRAP" : null;
        if (reason.equals("illegal instruction")) return number.equals("4") ? "SIGILL" : null;
        switch (number) {
            case "7": return "SIGBUS";
            case "8": return "SIGFPE";
            case "11": return "SIGSEGV";
            default: return null;
        }
    }

    private static void count(String line, LinkedHashMap<String, Entry> groups) {
        Matcher m = CRASH.matcher(line);
        if (!m.matches()) return;
        boolean extension = m.group(3) != null;
        String name = m.group(4);
        // A conservative subset: the executable must also name the enclosing bundle.
        if (!name.equals(m.group(extension ? 3 : 2)) || name.endsWith(" ") || IDENTIFIER.matcher(name).find())
            return;
        String signal = signal(m.group(1), m.group(5));
        if (signal == null) return;
        String key = (extension ? "e" : "a") + name + "/" + signal;
        Entry e = groups.get(key);
        if (e == null) groups.put(key, e = new Entry(extension, name, signal));
        e.count++;
    }

    static List<Entry> read(File log) throws IOException {
        if (Files.notExists(log.toPath(), LinkOption.NOFOLLOW_LINKS)) return Collections.emptyList();
        if (!Files.isRegularFile(log.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        byte[] tail;
        try (SeekableByteChannel in = Files.newByteChannel(log.toPath(),
                StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = in.size();
            int length = (int) Math.min(size, LIMIT);
            long from = size - length;
            // Include one boundary byte to tell a complete first line from the end of another.
            tail = new byte[length + 1];
            if (from == 0) tail[0] = '\n';
            in.position(Math.max(0, from - 1));
            ByteBuffer bytes = ByteBuffer.wrap(tail);
            if (from == 0) bytes.position(1);
            while (bytes.hasRemaining()) if (in.read(bytes) <= 0) throw new IOException();
        }

        // The log has no event timestamps. Order groups by the last complete report we saw.
        LinkedHashMap<String, Entry> groups = new LinkedHashMap<>(16, 0.75f, true);
        int start = -1;
        for (int i = 0; i < tail.length; i++) {
            if (tail[i] != '\n') continue;
            if (start >= 0 && i > start && i - start <= 1400 && tail[start] == 'i')
                count(new String(tail, start, i - start, StandardCharsets.UTF_8), groups);
            start = i + 1;
        }
        List<Entry> recent = new ArrayList<>(groups.values());
        Collections.reverse(recent);
        return recent.subList(0, Math.min(GROUPS, recent.size()));
    }
}
