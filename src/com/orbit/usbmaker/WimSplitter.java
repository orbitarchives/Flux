package com.orbit.usbmaker;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits a WIM file into spanned parts (.swm) the same way DISM /Split-Image
 * and wimlib do, so Windows Setup can read install.swm + install2.swm + ...
 * from a FAT32 drive. This is NOT a byte split: every part gets its own WIM
 * header, its own resource (offset) table and a copy of the XML data, and
 * resources are distributed whole across parts.
 *
 * Verified on desktop against wimlib (wiminfo / wimapply on the parts).
 */
public final class WimSplitter {

    public interface RandomSource {
        long size();
        void read(long offset, byte[] buf, int off, int len) throws IOException;
    }

    public interface PartSink {
        void write(byte[] buf, int off, int len) throws IOException;
    }

    public interface PartFactory {
        /** Called once per part, in order, before its bytes are written. */
        PartSink openPart(int partIndex, long partSize) throws IOException;
        void closePart(int partIndex) throws IOException;
    }

    public interface Progress { void onBytes(long done, long total); }

    private static final int HEADER_SIZE = 208;
    private static final int FLAG_SPANNED = 0x00000008;
    private static final int RES_METADATA = 0x02;

    private static long le64(byte[] b, int o) {
        long v = 0; for (int i = 7; i >= 0; i--) v = (v << 8) | (b[o + i] & 0xFFL); return v;
    }
    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }
    private static int le16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    private static void put64(byte[] b, int o, long v) { for (int i = 0; i < 8; i++) { b[o + i] = (byte) v; v >>= 8; } }
    private static void put32(byte[] b, int o, long v) { for (int i = 0; i < 4; i++) { b[o + i] = (byte) v; v >>= 8; } }
    private static void put16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }

    private static final class Res {
        long size; int flags; long offset; long origSize; int refCount; byte[] hash = new byte[20];
        int part; long newOffset;
    }

    /** Returns number of parts written. */
    public static int split(RandomSource in, long maxPartSize, PartFactory factory, Progress prog)
            throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        in.read(0, header, 0, HEADER_SIZE);
        String magic = new String(header, 0, 5, "US-ASCII");
        if (!magic.equals("MSWIM")) throw new IOException("install.wim is not a valid WIM file");
        int flags = le32(header, 16);
        long tableSize = le64(header, 48) & 0x00FFFFFFFFFFFFFFL;
        long tableOffset = le64(header, 48 + 8);
        long xmlSize = le64(header, 72) & 0x00FFFFFFFFFFFFFFL;
        long xmlOffset = le64(header, 72 + 8);
        long xmlOrig = le64(header, 72 + 16);
        int xmlFlags = header[72 + 7] & 0xFF;

        if (tableSize % 50 != 0) throw new IOException("Bad WIM offset table");
        int count = (int) (tableSize / 50);
        byte[] table = new byte[(int) tableSize];
        in.read(tableOffset, table, 0, table.length);
        List<Res> resources = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int o = i * 50;
            Res r = new Res();
            r.size = le64(table, o) & 0x00FFFFFFFFFFFFFFL;
            r.flags = table[o + 7] & 0xFF;
            r.offset = le64(table, o + 8);
            r.origSize = le64(table, o + 16);
            r.refCount = le32(table, o + 26);
            System.arraycopy(table, o + 30, r.hash, 0, 20);
            resources.add(r);
        }
        byte[] xml = new byte[(int) xmlSize];
        if (xmlSize > 0) in.read(xmlOffset, xml, 0, xml.length);

        // Assign resources to parts. Metadata goes to part 1 (Setup reads it
        // from the first part); the rest fill parts greedily in table order.
        long reserve = HEADER_SIZE + xmlSize + (long) count * 50 + 4096;
        long capacity = maxPartSize - reserve;
        if (capacity < (64L << 20)) throw new IOException("Split size too small");
        List<List<Res>> parts = new ArrayList<>();
        List<Res> cur = new ArrayList<>();
        parts.add(cur);
        long curBytes = 0;
        for (Res r : resources) if ((r.flags & RES_METADATA) != 0) {
            r.part = 0; cur.add(r); curBytes += r.size;
        }
        for (Res r : resources) {
            if ((r.flags & RES_METADATA) != 0) continue;
            if (r.size > capacity)
                throw new IOException("A single file inside install.wim is larger than the FAT32 limit; cannot split");
            if (curBytes + r.size > capacity && !cur.isEmpty()) {
                cur = new ArrayList<>(); parts.add(cur); curBytes = 0;
            }
            r.part = parts.size() - 1;
            cur.add(r); curBytes += r.size;
        }
        int totalParts = parts.size();
        long totalBytes = 0;
        for (Res r : resources) totalBytes += r.size;
        long done = 0;
        byte[] buf = new byte[512 * 1024];

        for (int p = 0; p < totalParts; p++) {
            List<Res> partRes = parts.get(p);
            long partTableSize = (long) partRes.size() * 50;
            long dataBytes = 0;
            for (Res r : partRes) dataBytes += r.size;
            long partSize = HEADER_SIZE + dataBytes + partTableSize + xmlSize;

            // Build this part's header
            byte[] h = header.clone();
            put32(h, 16, flags | FLAG_SPANNED);
            put16(h, 40, p + 1);            // part number
            put16(h, 42, totalParts);       // total parts
            long tableOff = HEADER_SIZE + dataBytes;
            writeResHdr(h, 48, partTableSize, 0, tableOff, partTableSize);
            writeResHdr(h, 72, xmlSize, xmlFlags, tableOff + partTableSize, xmlOrig);
            // boot metadata: keep only if that resource is in this part
            long bootMetaOff = le64(header, 96 + 8);
            Res bootRes = null;
            for (Res r : partRes) if (r.offset == bootMetaOff && (r.flags & RES_METADATA) != 0) bootRes = r;
            // (new offsets computed below; patch after)
            // integrity table: dropped
            for (int i = 124; i < 148; i++) h[i] = 0;

            long off = HEADER_SIZE;
            for (Res r : partRes) { r.newOffset = off; off += r.size; }
            if (bootRes != null) {
                writeResHdr(h, 96, bootRes.size, bootRes.flags, bootRes.newOffset, bootRes.origSize);
            } else {
                for (int i = 96; i < 120; i++) h[i] = 0;
                put32(h, 120, 0); // boot index
            }

            PartSink sink = factory.openPart(p, partSize);
            sink.write(h, 0, h.length);
            for (Res r : partRes) {
                long pos = r.offset, left = r.size;
                while (left > 0) {
                    int n = (int) Math.min(buf.length, left);
                    in.read(pos, buf, 0, n);
                    sink.write(buf, 0, n);
                    pos += n; left -= n; done += n;
                    if (prog != null) prog.onBytes(done, totalBytes);
                }
            }
            // offset table for this part
            byte[] t = new byte[(int) partTableSize];
            for (int i = 0; i < partRes.size(); i++) {
                Res r = partRes.get(i);
                int o = i * 50;
                writeResHdr(t, o, r.size, r.flags, r.newOffset, r.origSize);
                put16(t, o + 24, p + 1);
                put32(t, o + 26, r.refCount);
                System.arraycopy(r.hash, 0, t, o + 30, 20);
            }
            sink.write(t, 0, t.length);
            if (xmlSize > 0) sink.write(xml, 0, xml.length);
            factory.closePart(p);
        }
        return totalParts;
    }

    private static void writeResHdr(byte[] b, int o, long size, int flags, long offset, long origSize) {
        put64(b, o, (size & 0x00FFFFFFFFFFFFFFL) | ((long) (flags & 0xFF) << 56));
        put64(b, o + 8, offset);
        put64(b, o + 16, origSize);
    }

    public static boolean isWim(RandomSource in) {
        try {
            byte[] m = new byte[8];
            in.read(0, m, 0, 8);
            return new String(m, 0, 5, "US-ASCII").equals("MSWIM");
        } catch (IOException e) { return false; }
    }
}
