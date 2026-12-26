package com.orbit.usbmaker;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal ISO 9660 reader with Joliet (UCS-2) support — enough to list and
 * stream every file out of a Windows or Linux ISO. Windows ISOs carry Joliet
 * names, which is what we prefer so long file names survive.
 */
public final class Iso9660 {

    public static final class Entry {
        public String path;        // e.g. sources/install.wim (forward slashes, no leading slash)
        public boolean directory;
        public long extent;        // LBA in 2048-byte sectors
        public long size;
    }

    public interface Source {
        long size() throws IOException;
        void read(long offset, byte[] buf, int off, int len) throws IOException;
    }

    public static Source fromFileChannel(final FileChannel ch) {
        return new Source() {
            public long size() throws IOException { return ch.size(); }
            public void read(long offset, byte[] buf, int off, int len) throws IOException {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, off, len);
                long pos = offset;
                while (bb.hasRemaining()) {
                    int n = ch.read(bb, pos);
                    if (n < 0) throw new IOException("Unexpected end of ISO");
                    pos += n;
                }
            }
        };
    }

    public static Source fromRandomAccess(final RandomAccessFile raf) {
        return new Source() {
            public long size() throws IOException { return raf.length(); }
            public void read(long offset, byte[] buf, int off, int len) throws IOException {
                synchronized (raf) { raf.seek(offset); raf.readFully(buf, off, len); }
            }
        };
    }

    private final Source src;
    private final List<Entry> entries = new ArrayList<>();
    public boolean joliet;

    private Iso9660(Source src) { this.src = src; }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    public static Iso9660 open(Source src) throws IOException {
        Iso9660 iso = new Iso9660(src);
        byte[] sec = new byte[2048];
        byte[] rootRecord = null;
        boolean joliet = false;
        for (int lba = 16; lba < 64; lba++) {
            src.read(lba * 2048L, sec, 0, 2048);
            if (sec[1] != 'C' || sec[2] != 'D' || sec[3] != '0' || sec[4] != '0' || sec[5] != '1')
                break;
            int type = sec[0] & 0xFF;
            if (type == 255) break;
            if (type == 1 && rootRecord == null) {           // Primary VD
                rootRecord = new byte[34];
                System.arraycopy(sec, 156, rootRecord, 0, 34);
            } else if (type == 2) {                          // Supplementary VD
                // Joliet escape sequences: %/@, %/C, %/E at offset 88
                if (sec[88] == 0x25 && sec[89] == 0x2F && (sec[90] == 0x40 || sec[90] == 0x43 || sec[90] == 0x45)) {
                    rootRecord = new byte[34];
                    System.arraycopy(sec, 156, rootRecord, 0, 34);
                    joliet = true;
                    break;
                }
            }
        }
        if (rootRecord == null) throw new IOException("Not an ISO 9660 image");
        iso.joliet = joliet;
        long rootExtent = le32(rootRecord, 2) & 0xFFFFFFFFL;
        long rootSize = le32(rootRecord, 10) & 0xFFFFFFFFL;
        iso.walk("", rootExtent, rootSize, 0);
        return iso;
    }

    private void walk(String prefix, long extent, long size, int depth) throws IOException {
        if (depth > 16) return;
        byte[] data = new byte[(int) Math.min(size, 64L << 20)];
        src.read(extent * 2048L, data, 0, data.length);
        int pos = 0;
        while (pos < data.length) {
            int recLen = data[pos] & 0xFF;
            if (recLen == 0) { // padding to next sector
                pos = ((pos / 2048) + 1) * 2048;
                continue;
            }
            if (pos + recLen > data.length) break;
            long ext = le32(data, pos + 2) & 0xFFFFFFFFL;
            long sz = le32(data, pos + 10) & 0xFFFFFFFFL;
            int flags = data[pos + 25] & 0xFF;
            int nameLen = data[pos + 32] & 0xFF;
            String name;
            if (nameLen == 1 && (data[pos + 33] == 0 || data[pos + 33] == 1)) {
                pos += recLen; continue; // . and ..
            }
            if (joliet) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i + 1 < nameLen; i += 2)
                    sb.append((char) (((data[pos + 33 + i] & 0xFF) << 8) | (data[pos + 34 + i] & 0xFF)));
                name = sb.toString();
            } else {
                name = new String(data, pos + 33, nameLen, "US-ASCII");
                int semi = name.indexOf(';');
                if (semi >= 0) name = name.substring(0, semi);
                if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
                name = name.toLowerCase();
            }
            boolean isDir = (flags & 2) != 0;
            Entry e = new Entry();
            e.path = prefix.isEmpty() ? name : prefix + "/" + name;
            e.directory = isDir; e.extent = ext; e.size = sz;
            entries.add(e);
            pos += recLen;
            if (isDir) walk(e.path, ext, sz, depth + 1);
        }
    }

    public List<Entry> entries() { return entries; }

    public Entry find(String path) {
        for (Entry e : entries) if (e.path.equalsIgnoreCase(path)) return e;
        return null;
    }

    public boolean has(String path) { return find(path) != null; }

    /** Stream a file's bytes in chunks. */
    public interface ChunkSink { void chunk(byte[] buf, int off, int len) throws IOException; }

    public void stream(Entry e, ChunkSink sink) throws IOException {
        byte[] buf = new byte[256 * 1024];
        long pos = e.extent * 2048L, left = e.size;
        while (left > 0) {
            int n = (int) Math.min(buf.length, left);
            src.read(pos, buf, 0, n);
            sink.chunk(buf, 0, n);
            pos += n; left -= n;
        }
    }

    public void readAt(Entry e, long fileOffset, byte[] buf, int off, int len) throws IOException {
        src.read(e.extent * 2048L + fileOffset, buf, off, len);
    }
}
