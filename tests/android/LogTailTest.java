// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// Run against the panel APK with app_process. Change the file just after tail samples its length.
public class LogTailTest {
    private static void check(String initial, int limit, String append, String expected) throws Exception {
        File log = File.createTempFile("tail", ".log");
        try {
            Files.write(log.toPath(), initial.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream zip = new ByteArrayOutputStream();
            try (ZipOutputStream out = new ZipOutputStream(zip) {
                @Override public void putNextEntry(ZipEntry entry) throws IOException {
                    super.putNextEntry(entry);
                    if (append == null) Files.write(log.toPath(), new byte[0]);
                    else Files.write(log.toPath(), append.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
                }
            }) {
                LogShare.tail(out, "test.log", log, limit);
            }
            try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip.toByteArray()))) {
                if (in.getNextEntry() == null) throw new AssertionError();
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                for (int b; (b = in.read()) >= 0;) data.write(b);
                String actual = data.toString("UTF-8").replaceFirst("^\\[the first [^\\n]+\\]\\n", "");
                if (!expected.equals(actual)) throw new AssertionError("Got " + actual);
            }
        } finally {
            log.delete();
        }
    }

    private static File archive(File dir, int value) throws IOException {
        return LogShare.archive(dir, out -> {
            out.putNextEntry(new ZipEntry("sample"));
            out.write(value);
        });
    }

    private static void previousBoot() throws IOException {
        File dir = Files.createTempDirectory("boot").toFile();
        File log = new File(dir, "ikernel.log");
        File previous = new File(dir, "ikernel.previous.log");
        try {
            byte[] large = new byte[65540];
            large[3] = '\n';
            large[large.length - 2] = '\n';
            large[large.length - 1] = 'a';
            Files.write(log.toPath(), large);
            LogShare.beforeBoot(dir);
            if (previous.length() != 65536) throw new AssertionError("exact line boundary");
            large[3] = 'x';
            Files.write(log.toPath(), large);
            LogShare.beforeBoot(dir);
            if (previous.length() != 1 || Files.readAllBytes(previous.toPath())[0] != 'a')
                throw new AssertionError("partial line");
            Files.delete(log.toPath());
            LogShare.beforeBoot(dir);
            if (previous.exists()) throw new AssertionError("stale boot");
        } finally {
            log.delete();
            previous.delete();
            dir.delete();
        }
    }

    private static void rotation() throws IOException {
        previousBoot();
        File dir = Files.createTempDirectory("share").toFile();
        try {
            File first = archive(dir, 1);
            try {
                LogShare.archive(dir, out -> { throw new IOException("write failed"); });
                throw new AssertionError("failure swallowed");
            } catch (IOException expected) {
                if (!first.isFile() || dir.list().length != 1) throw new AssertionError("failed retry");
            }
            File second = archive(dir, 2);
            if (LogProvider.uri(first).equals(LogProvider.uri(second))) throw new AssertionError("same URI");
            try (ZipInputStream in = new ZipInputStream(Files.newInputStream(first.toPath()))) {
                if (in.getNextEntry() == null || in.read() != 1) throw new AssertionError("first changed");
            }
            // Two exports in the same clock tick must retain the most recently shared file.
            if (!first.setLastModified(second.lastModified())) throw new AssertionError("mtime");
            File third = archive(dir, 3);
            if (first.exists() || !second.isFile() || !third.isFile() || dir.list().length != 2)
                throw new AssertionError("rotation");
        } finally {
            for (File file : dir.listFiles()) file.delete();
            dir.delete();
        }
    }

    private static void excerpt(String content, int limit, String expected) throws IOException {
        File log = File.createTempFile("excerpt", ".log");
        try {
            Files.write(log.toPath(), content.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            LogShare.appendExcerpt(out, log, limit);
            String header = expected.isEmpty() ? "" : "\n--- " + log.getName() + " ---\n";
            if (!(header + expected).equals(out.toString())) throw new AssertionError(out.toString());
        } finally {
            log.delete();
        }
    }

    public static void main(String[] args) throws Exception {
        rotation();
        excerpt("", 4, "");
        excerpt("aaa\nbbb\n", 4, "bbb\n");
        excerpt("aaa\nbbb\n", 3, "");
        excerpt("abc\n中文", 7, "中文");
        StringBuilder hundred = new StringBuilder();
        for (int i = 0; i < 100; i++) hundred.append(i).append('\n');
        excerpt("old\n" + hundred, 8192, hundred.toString());
        excerpt("old\n" + hundred.toString().trim(), 8192, hundred.toString().trim());
        FutureTask<Void> task = new FutureTask<>(() -> {
            check("aaa\nbbb\n", 6, null, "");
            check("aaa\nbbb\n", 6, "new\n", "bbb\n");
            check("aaa\nbbb\n", 4, "", "bbb\n");
            check("aaa\nbbb\n", 8, "new\n", "aaa\nbbb\n");
            check("xx" + new String(new char[70000]) + "\nbbb\n", 70006, "", "bbb\n");
            check("unfinished", 3, "", "");
            return null;
        });
        Thread reader = new Thread(task);
        reader.setDaemon(true);
        reader.start();
        task.get(5, TimeUnit.SECONDS);
        System.out.println("LogTail OK");
    }
}
