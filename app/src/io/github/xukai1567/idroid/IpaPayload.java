// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/**
 * The app an unpacked IPA holds, checked before iOS is asked to install it.
 *
 * The daemon that installs (guest/installer/idroid-installd.m, installEntry) refuses the same
 * things, but only after the whole IPA has been copied into the inbox: a stream that ended early,
 * or an archive whose Payload/ holds the app without the files that make it one, is published as
 * a finished job and fails in iOS. Saying so here fails the job in the panel instead, and the
 * reasons are the daemon's own words, so the install history localizes them the same way.
 */
final class IpaPayload {
    static final String ONE_APP = "The IPA file does not have one app in it.";
    static final String BAD_INFO = "Its Info.plist cannot be read (it is not a property list).";
    static final String NO_NAMES = "Its Info.plist has no bundle identifier or executable.";
    static final String NO_EXECUTABLE = "Its executable is missing.";
    private static final long MAX_INFO = 16L << 20;

    private IpaPayload() { }

    /**
     * macOS's ._NAME beside NAME: the extended attributes of NAME, not a file of the app.
     *
     * The installer leaves those out of what it publishes (Installer.extract), because the daemon
     * counts every entry of Payload/ whose extension is app: Payload/._Name.app is a second app to
     * it, and the install fails. scripts/install-ipa.sh leaves them out the same way.
     */
    static boolean sidecar(String name) {
        int end = name.endsWith("/") ? name.length() - 1 : name.length();
        int slash = name.lastIndexOf('/', end - 1);
        return name.startsWith("._", slash + 1);
    }

    /** What the daemon would say about the app in `staging`, or null when it can install it. */
    static String check(File staging) {
        File payload = new File(staging, "Payload");
        String[] names = payload.list();
        if (names == null) return ONE_APP;
        File app = null;
        int apps = 0;
        for (String name : names) {
            if (!name.endsWith(".app")) continue;
            if (++apps > 1) return ONE_APP;
            app = new File(payload, name);
        }
        if (apps != 1 || app == null || !app.isDirectory()) return ONE_APP;
        File plist = new File(app, "Info.plist");
        if (!plist.isFile() || plist.length() == 0 || plist.length() > MAX_INFO) return BAD_INFO;
        Map<String, String> info;
        try {
            info = read(Files.readAllBytes(plist.toPath()));
        } catch (IOException | RuntimeException unreadable) {
            return BAD_INFO;
        }
        if (info == null) return BAD_INFO;
        String bundle = info.get("CFBundleIdentifier"), exe = info.get("CFBundleExecutable");
        if (bundle == null || bundle.isEmpty()) return NO_NAMES;
        // The daemon builds the executable's path from this name: it has to be a name.
        if (exe == null || exe.isEmpty() || exe.equals(".") || exe.equals("..") || exe.indexOf('/') >= 0)
            return NO_NAMES;
        File binary = new File(app, exe);
        if (!binary.isFile() || binary.length() == 0) return NO_EXECUTABLE;
        return null;
    }

    /** The top-level dictionary of a property list, in either of the two formats. */
    private static Map<String, String> read(byte[] data) {
        byte[] binary = {'b', 'p', 'l', 'i', 's', 't', '0', '0'};
        boolean binaryFormat = data.length > binary.length;
        for (int i = 0; binaryFormat && i < binary.length; i++) binaryFormat = data[i] == binary[i];
        return binaryFormat ? binary(data) : xml(data);
    }

    /** Only the strings of the top-level dictionary are wanted: the rest is skipped by reference. */
    private static Map<String, String> xml(byte[] data) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setExpandEntityReferences(false);
            feature(factory, "http://xml.org/sax/features/external-general-entities", false);
            feature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // Every real Info.plist declares Apple's DTD; none needs what it points at.
            builder.setEntityResolver((id, system) -> new InputSource(new ByteArrayInputStream(new byte[0])));
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException {
                    throw e;
                }
            });
            Document document = builder.parse(new ByteArrayInputStream(data));
            Element dict = dictionary(document.getDocumentElement());
            if (dict == null) return null;
            Map<String, String> values = new HashMap<>();
            String key = null;
            for (Node n = dict.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() != Node.ELEMENT_NODE) continue;
                Element e = (Element) n;
                if (e.getTagName().equals("key")) {
                    // Two keys in a row: the first has no value, so this is not a property list.
                    if (key != null) return null;
                    key = e.getTextContent();
                } else {
                    if (key == null) return null;  // a value with no key
                    if (e.getTagName().equals("string")) values.put(key, e.getTextContent());
                    key = null;
                }
            }
            if (key != null) return null;  // a key left without a value
            return values;
        } catch (Exception unreadable) {
            return null;  // not a property list this parser takes, or not one at all
        }
    }

    private static void feature(DocumentBuilderFactory factory, String name, boolean value) {
        try {
            factory.setFeature(name, value);
        } catch (Exception unknown) {
            // Parsers differ in which of these they know; the resolver above still refuses entities.
        }
    }

    private static Element dictionary(Element root) {
        if (root == null) return null;
        Element top = root;
        if (root.getTagName().equals("plist")) {
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n.getNodeType() == Node.ELEMENT_NODE) { top = (Element) n; break; }
            }
        }
        return top.getTagName().equals("dict") ? top : null;
    }

    /** bplist00: an offset table in the trailer, then objects by reference. */
    private static Map<String, String> binary(byte[] data) {
        int trailer = data.length - 32;
        if (trailer < 8) return null;
        int offsetSize = data[trailer + 6] & 0xff, refSize = data[trailer + 7] & 0xff;
        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8) return null;
        long objects = unsigned(data, trailer + 8, 8), top = unsigned(data, trailer + 16, 8),
                table = unsigned(data, trailer + 24, 8);
        // The offset table ends where the trailer begins, and holds one entry per object.
        if (objects < 1 || top < 0 || top >= objects || table < 8 || table > trailer) return null;
        if (objects > (trailer - table) / offsetSize) return null;
        long start = position(data, table, offsetSize, top);
        if (start < 0) return null;
        int marker = data[(int) start] & 0xff;
        if ((marker & 0xf0) != 0xd0) return null;
        int[] next = new int[1];
        long count = length(data, marker, (int) start + 1, next);
        if (count < 0 || next[0] < 0 || count > (trailer - next[0]) / refSize / 2) return null;
        int keys = next[0], values = keys + (int) count * refSize;
        Map<String, String> out = new HashMap<>();
        for (int i = 0; i < count; i++) {
            long keyRef = unsigned(data, keys + i * refSize, refSize);
            long valueRef = unsigned(data, values + i * refSize, refSize);
            // A reference outside the object count makes the whole list unreadable, not just a pair.
            if (keyRef < 0 || keyRef >= objects || valueRef < 0 || valueRef >= objects) return null;
            long keyAt = position(data, table, offsetSize, keyRef);
            if (keyAt < 0) return null;  // the offset table names no object for this key
            String key = string(data, table, keyAt);
            if (key == null) return null;  // keys are strings, and this one is not one
            long valueAt = position(data, table, offsetSize, valueRef);
            if (valueAt < 0) return null;  // the table names no object for this value either
            int valueMarker = data[(int) valueAt] & 0xff, type = valueMarker & 0xf0;
            // A value that is a well-formed object of another type (a bool, a number, an array)
            // is a valid property list, and is not wanted here.
            if (type != 0x50 && type != 0x60) continue;
            String value = string(data, table, valueAt);
            if (value == null) return null;  // a string whose length or bytes run past the objects
            out.put(key, value);
        }
        return out;
    }

    /** Where object `ref` starts, or -1 when the offset table gives no object of the region. */
    private static long position(byte[] data, long table, int offsetSize, long ref) {
        if (ref < 0) return -1;
        long at = table + ref * offsetSize;
        if (at < 0 || at + offsetSize > data.length) return -1;
        long pos = unsigned(data, (int) at, offsetSize);
        return pos >= 8 && pos < table ? pos : -1;
    }

    /** The string at `pos`, or null when it is not one or its bytes run past the objects. */
    private static String string(byte[] data, long table, long pos) {
        int marker = data[(int) pos] & 0xff, type = marker & 0xf0;
        if (type != 0x50 && type != 0x60) return null;
        int[] next = new int[1];
        long length = length(data, marker, (int) pos + 1, next);
        if (length < 0) return null;
        long bytes = type == 0x60 ? length * 2 : length;
        if (next[0] < 0 || bytes > table - next[0]) return null;
        return new String(data, next[0], (int) bytes,
                type == 0x60 ? StandardCharsets.UTF_16BE : StandardCharsets.US_ASCII);
    }

    /** A count: the marker's low nibble, or the integer object that 0xf points at. */
    private static long length(byte[] data, int marker, int pos, int[] next) {
        int n = marker & 0x0f;
        if (n != 0x0f) { next[0] = pos; return n; }
        if (pos >= data.length) return -1;
        int extended = data[pos] & 0xff, power = extended & 0x0f;
        if ((extended & 0xf0) != 0x10 || power > 3) return -1;
        int width = 1 << power;
        long value = unsigned(data, pos + 1, width);
        next[0] = pos + 1 + width;
        return value;
    }

    private static final long EOCD_SIG = 0x06054b50L;
    private static final long ZIP64_EOCD_LOCATOR_SIG = 0x07064b50L;
    private static final long ZIP64_EOCD_SIG = 0x06064b50L;
    private static final long CD_HEADER_SIG = 0x02014b50L;
    private static final int UNIX_CREATOR_OS = 3;
    private static final int UNIX_FILE_TYPE_MASK = 0170000;
    private static final int UNIX_SYMLINK_MODE = 0120000;
    private static final int MAX_SYMLINK_NAME_BYTES = 4096;

    /** Per-entry ZIP central-directory symlink flags keyed by archive entry name. */
    static final class Symlinks {
        static final Symlinks EMPTY = new Symlinks(Collections.<String, Deque<Boolean>>emptyMap());
        private final Map<String, Deque<Boolean>> byName;

        Symlinks(Map<String, Deque<Boolean>> byName) {
            this.byName = byName;
        }

        boolean isEmpty() {
            return byName.isEmpty();
        }

        boolean nextIsSymlink(String name) {
            Deque<Boolean> flags = byName.get(name);
            return flags != null && !flags.isEmpty() && flags.removeFirst();
        }

        Set<String> names() {
            Set<String> out = new HashSet<>();
            for (Map.Entry<String, Deque<Boolean>> e : byName.entrySet()) {
                if (e.getValue().contains(Boolean.TRUE)) out.add(e.getKey());
            }
            return out;
        }
    }

    private static final class EntryOrder {
        final long localOffset;
        final int cdIndex;
        final boolean symlink;

        EntryOrder(long localOffset, int cdIndex, boolean symlink) {
            this.localOffset = localOffset;
            this.cdIndex = cdIndex;
            this.symlink = symlink;
        }
    }

    /**
     * Reads ZIP central-directory UNIX symlink flags ({@code S_IFLNK}) per archive entry occurrence.
     * {@link java.util.zip.ZipInputStream} exposes only local file headers, which omit external
     * file attributes needed to distinguish symlinks from regular files.
     */
    static Symlinks readSymlinks(File zipFile) {
        if (zipFile == null) return Symlinks.EMPTY;
        try (RandomAccessFile raf = new RandomAccessFile(zipFile, "r")) {
            long len = raf.length();
            if (len < 22) return Symlinks.EMPTY;
            int tailLen = (int) Math.min(len, 22L + 65535L);
            long tailStart = len - tailLen;
            byte[] tail = new byte[tailLen];
            raf.seek(tailStart);
            raf.readFully(tail);

            int eocd = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (le32(tail, i) == EOCD_SIG && i + 22 + le16(tail, i + 20) == tailLen) {
                    eocd = i;
                    break;
                }
            }
            if (eocd < 0) return Symlinks.EMPTY;

            int entries16 = le16(tail, eocd + 10);
            long cdSize = le32(tail, eocd + 12);
            long cdOffset = le32(tail, eocd + 16);
            if (entries16 == 0xffff || cdSize == 0xffffffffL || cdOffset == 0xffffffffL) {
                long locPos = tailStart + eocd - 20;
                if (locPos < 0) return Symlinks.EMPTY;
                byte[] loc = new byte[20];
                raf.seek(locPos);
                raf.readFully(loc);
                if (le32(loc, 0) != ZIP64_EOCD_LOCATOR_SIG) return Symlinks.EMPTY;
                long zip64Offset = le64(loc, 8);
                if (zip64Offset < 0 || zip64Offset > len - 56) return Symlinks.EMPTY;
                byte[] z64 = new byte[56];
                raf.seek(zip64Offset);
                raf.readFully(z64);
                if (le32(z64, 0) != ZIP64_EOCD_SIG) return Symlinks.EMPTY;
                cdSize = le64(z64, 40);
                cdOffset = le64(z64, 48);
            }
            if (cdOffset < 0 || cdSize <= 0 || cdOffset > len || cdSize > len - cdOffset) {
                return Symlinks.EMPTY;
            }

            // Pass 1: find all names that appear as UNIX symlinks at least once.
            Set<String> symlinkNames = new HashSet<>();
            raf.seek(cdOffset);
            InputStream pass1 = new BufferedInputStream(Channels.newInputStream(raf.getChannel()), 1 << 16);
            byte[] hdr = new byte[46];
            long consumed = 0;
            while (consumed + 46 <= cdSize) {
                if (!readExact(pass1, hdr, 46) || le32(hdr, 0) != CD_HEADER_SIG) break;
                int verMadeBy = le16(hdr, 4);
                int nameLen = le16(hdr, 28);
                int extraLen = le16(hdr, 30);
                int commentLen = le16(hdr, 32);
                long extAttrs = le32(hdr, 38);
                long entryBytes = 46L + nameLen + extraLen + commentLen;
                if (consumed + entryBytes > cdSize) break;
                boolean symlink = (verMadeBy >>> 8) == UNIX_CREATOR_OS
                        && (((extAttrs >>> 16) & UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_MODE);
                if (symlink && nameLen > 0 && nameLen <= MAX_SYMLINK_NAME_BYTES) {
                    byte[] nameBytes = new byte[nameLen];
                    if (!readExact(pass1, nameBytes, nameLen)) break;
                    symlinkNames.add(new String(nameBytes, StandardCharsets.UTF_8));
                    if (!skipExact(pass1, (long) extraLen + commentLen)) break;
                } else {
                    if (!skipExact(pass1, (long) nameLen + extraLen + commentLen)) break;
                }
                consumed += entryBytes;
            }
            if (symlinkNames.isEmpty()) return Symlinks.EMPTY;

            // Pass 2: record per-occurrence types in stream order for symlinkNames (handles mixed duplicates).
            Map<String, List<EntryOrder>> occurrences = new HashMap<>();
            raf.seek(cdOffset);
            try (BufferedInputStream pass2 = new BufferedInputStream(Channels.newInputStream(raf.getChannel()), 1 << 16)) {
                consumed = 0;
                int cdIndex = 0;
                while (consumed + 46 <= cdSize) {
                    if (!readExact(pass2, hdr, 46) || le32(hdr, 0) != CD_HEADER_SIG) break;
                    int verMadeBy = le16(hdr, 4);
                    int nameLen = le16(hdr, 28);
                    int extraLen = le16(hdr, 30);
                    int commentLen = le16(hdr, 32);
                    long extAttrs = le32(hdr, 38);
                    long localOffset = le32(hdr, 42);
                    long entryBytes = 46L + nameLen + extraLen + commentLen;
                    if (consumed + entryBytes > cdSize) break;
                    if (nameLen > 0 && nameLen <= MAX_SYMLINK_NAME_BYTES) {
                        byte[] nameBytes = new byte[nameLen];
                        if (!readExact(pass2, nameBytes, nameLen)) break;
                        String name = new String(nameBytes, StandardCharsets.UTF_8);
                        if (symlinkNames.contains(name)) {
                            boolean symlink = (verMadeBy >>> 8) == UNIX_CREATOR_OS
                                    && (((extAttrs >>> 16) & UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_MODE);
                            List<EntryOrder> list = occurrences.get(name);
                            if (list == null) {
                                list = new ArrayList<>();
                                occurrences.put(name, list);
                            }
                            list.add(new EntryOrder(localOffset, cdIndex, symlink));
                        }
                        if (!skipExact(pass2, (long) extraLen + commentLen)) break;
                    } else {
                        if (!skipExact(pass2, (long) nameLen + extraLen + commentLen)) break;
                    }
                    consumed += entryBytes;
                    cdIndex++;
                }
            }

            Map<String, Deque<Boolean>> byName = new HashMap<>();
            Comparator<EntryOrder> byStreamOrder = new Comparator<EntryOrder>() {
                @Override public int compare(EntryOrder a, EntryOrder b) {
                    int c = Long.compare(a.localOffset, b.localOffset);
                    return c != 0 ? c : Integer.compare(a.cdIndex, b.cdIndex);
                }
            };
            for (Map.Entry<String, List<EntryOrder>> e : occurrences.entrySet()) {
                List<EntryOrder> list = e.getValue();
                if (list.size() > 1) Collections.sort(list, byStreamOrder);
                Deque<Boolean> flags = new ArrayDeque<>(list.size());
                for (EntryOrder item : list) flags.addLast(item.symlink);
                byName.put(e.getKey(), flags);
            }
            return new Symlinks(byName);
        } catch (IOException | RuntimeException unavailable) {
            return Symlinks.EMPTY;
        }
    }

    /**
     * Checks that a symlink target is a non-empty relative path whose lexically normalized
     * destination stays strictly inside the owning {@code .app} bundle (or {@code payloadRoot} if
     * the link is not inside a top-level {@code .app}).
     */
    static boolean symlinkTargetSafe(File payloadRoot, File linkFile, String rawTarget) {
        if (payloadRoot == null || linkFile == null || rawTarget == null
                || rawTarget.isEmpty() || rawTarget.indexOf('\0') >= 0 || rawTarget.startsWith("/")) {
            return false;
        }
        File parent = linkFile.getParentFile();
        if (parent == null) return false;
        Path root = payloadRoot.toPath().toAbsolutePath().normalize();
        Path parentPath = parent.toPath().toAbsolutePath().normalize();
        Path linkPath = linkFile.toPath().toAbsolutePath().normalize();
        if (!parentPath.startsWith(root) || !linkPath.startsWith(root) || linkPath.equals(root)) {
            return false;
        }
        Path relLink = root.relativize(linkPath);
        Path boundary = relLink.getNameCount() >= 2 && relLink.getName(0).toString().endsWith(".app")
                ? root.resolve(relLink.getName(0))
                : root;
        Path resolved = parentPath.resolve(rawTarget).normalize();
        return resolved.startsWith(boundary) && !resolved.equals(boundary);
    }

    private static boolean readExact(InputStream in, byte[] dst, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(dst, off, len - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static boolean skipExact(InputStream in, long bytes) throws IOException {
        long left = bytes;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped > 0) {
                left -= skipped;
            } else if (in.read() < 0) {
                return false;
            } else {
                left--;
            }
        }
        return true;
    }

    private static int le16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long le32(byte[] b, int off) {
        return (b[off] & 0xffL)
                | ((b[off + 1] & 0xffL) << 8)
                | ((b[off + 2] & 0xffL) << 16)
                | ((b[off + 3] & 0xffL) << 24);
    }

    private static long le64(byte[] b, int off) {
        long value = 0;
        for (int i = 0; i < 8; i++) value |= (b[off + i] & 0xffL) << (i * 8);
        return value;
    }

    private static long unsigned(byte[] data, int pos, int size) {
        if (pos < 0 || size < 1 || size > 8 || pos + size > data.length) return -1;
        long value = 0;
        for (int i = 0; i < size; i++) value = (value << 8) | (data[pos + i] & 0xffL);
        return value;
    }
}
