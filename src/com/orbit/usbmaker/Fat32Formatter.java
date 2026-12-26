package com.orbit.usbmaker;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.zip.CRC32;

/**
 * Writes a partition table (MBR or GPT) with a single FAT32 partition and a
 * clean FAT32 filesystem (boot sector, FSInfo, two FATs, empty root dir).
 * Pure Java, no Android dependencies, so it can be unit-tested on a desktop
 * against fsck.fat / mtools / sgdisk / QEMU.
 *
 * Boot support:
 *  - UEFI: the ISO's signed efi/boot/bootx64.efi is copied as a file;
 *    firmware finds the FAT32 partition via MBR or GPT.
 *  - Legacy BIOS (MBR only): original FLUX boot code in the MBR loads the
 *    active partition's boot sector; original FAT32 VBR code (offset 90)
 *    finds BOOTMGR in the root directory and loads it to 2000:0000.
 *    The VBR code is always written (harmless under UEFI/GPT), the MBR
 *    code is written for the MBR scheme, so an MBR drive dual-boots.
 *  - Legacy + GPT is rejected: legacy BIOS generally cannot boot Windows
 *    from a GPT disk.
 */
public final class Fat32Formatter {

    public static final long PART_START = 2048; // 1 MiB alignment
    public static final int SCHEME_MBR = 0;
    public static final int SCHEME_GPT = 1;

    public static final class Result {
        public long partitionStart, partitionSectors, totalBytes;
        public int sectorsPerCluster, fatSectors;
        public int scheme;
        public boolean legacyBoot;
    }

    private static void put16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
    private static void put32(byte[] b, int o, long v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }
    private static void put64(byte[] b, int o, long v) { put32(b, o, v); put32(b, o + 4, v >>> 32); }

    /** Write a GUID in GPT on-disk (mixed-endian) form. */
    private static void putGuid(byte[] b, int o, UUID u) {
        long msb = u.getMostSignificantBits(), lsb = u.getLeastSignificantBits();
        put32(b, o, msb >>> 32);            // time_low, little-endian
        put16(b, o + 4, (int) (msb >>> 16)); // time_mid
        put16(b, o + 6, (int) msb);          // time_hi_and_version
        for (int i = 0; i < 8; i++) b[o + 8 + i] = (byte) (lsb >>> (56 - 8 * i));
    }

    // Microsoft Basic Data partition type GUID EBD0A0A2-B9E5-4433-87C0-68B6B72699C7
    private static final UUID BASIC_DATA =
            UUID.fromString("EBD0A0A2-B9E5-4433-87C0-68B6B72699C7");

    public static Result format(BlockDevice dev, String label) throws IOException {
        return format(dev, label, SCHEME_MBR, true);
    }

    public static Result format(BlockDevice dev, String label, int scheme, boolean legacyBoot)
            throws IOException {
        if (scheme == SCHEME_GPT && legacyBoot)
            throw new IOException("Legacy BIOS cannot boot Windows from GPT — use MBR for Legacy, or UEFI for GPT");
        long totalSectors = dev.sectorCount();
        if (totalSectors < PART_START + 65536) throw new IOException("Drive too small (need at least ~64 MB)");

        long partSectors;
        if (scheme == SCHEME_GPT) {
            // Last usable LBA leaves room for backup entries (32) + header (1).
            long lastUsable = totalSectors - 34;
            partSectors = lastUsable - PART_START + 1;
        } else {
            partSectors = totalSectors - PART_START;
        }
        long partBytes = partSectors * 512L;

        int spc;
        if (partBytes <= 8L << 30) spc = 8;            // 4 KiB clusters up to 8 GiB
        else if (partBytes <= 16L << 30) spc = 16;     // 8 KiB
        else if (partBytes <= 32L << 30) spc = 32;     // 16 KiB
        else spc = 64;                                  // 32 KiB above 32 GiB (FAT32 allows it)

        final int reserved = 32, nfats = 2;
        // Iterative FAT size: fatSectors = ceil((clusters + 2) * 4 / 512)
        long fatSectors = 1;
        for (int i = 0; i < 16; i++) {
            long dataSectors = partSectors - reserved - nfats * fatSectors;
            long clusters = dataSectors / spc;
            long needed = ((clusters + 2) * 4 + 511) / 512;
            if (needed == fatSectors) break;
            fatSectors = needed;
        }
        long dataSectors = partSectors - reserved - nfats * fatSectors;
        long clusters = dataSectors / spc;
        if (clusters < 65525) throw new IOException("Drive too small for FAT32");
        if (clusters > 0x0FFFFFF5L) throw new IOException("Drive too large for FAT32");

        String volLabel = (label == null ? "ORBIT USB" : label.toUpperCase());
        if (volLabel.length() > 11) volLabel = volLabel.substring(0, 11);
        while (volLabel.length() < 11) volLabel += " ";

        byte[] zero = new byte[512 * 8];
        if (scheme == SCHEME_GPT) writeGpt(dev, totalSectors, partSectors, volLabel.trim());
        else writeMbr(dev, totalSectors, partSectors);

        // ---- FAT32 boot sector (with FLUX legacy VBR boot code at 90) ----
        byte[] bs = new byte[512];
        bs[0] = (byte) 0xEB; bs[1] = 0x58; bs[2] = (byte) 0x90; // jmp to offset 90
        System.arraycopy("FLUX    ".getBytes("US-ASCII"), 0, bs, 3, 8);
        put16(bs, 11, 512);                 // bytes per sector
        bs[13] = (byte) spc;                // sectors per cluster
        put16(bs, 14, reserved);            // reserved sectors
        bs[16] = (byte) nfats;
        put16(bs, 17, 0);                   // root entries (0 for FAT32)
        put16(bs, 19, 0);                   // total sectors 16
        bs[21] = (byte) 0xF8;               // media
        put16(bs, 22, 0);                   // FAT size 16
        put16(bs, 24, 63);                  // sectors per track
        put16(bs, 26, 255);                 // heads
        put32(bs, 28, PART_START);          // hidden sectors
        put32(bs, 32, Math.min(partSectors, 0xFFFFFFFFL));
        put32(bs, 36, fatSectors);          // FAT size 32
        put16(bs, 40, 0);                   // ext flags: both FATs active
        put16(bs, 42, 0);                   // fs version
        put32(bs, 44, 2);                   // root cluster
        put16(bs, 48, 1);                   // FSInfo sector
        put16(bs, 50, 6);                   // backup boot sector
        bs[64] = (byte) 0x80;               // drive number
        bs[66] = 0x29;                      // extended boot signature
        put32(bs, 67, (int) (System.currentTimeMillis() & 0xFFFFFFFFL)); // volume id
        System.arraycopy(volLabel.getBytes("US-ASCII"), 0, bs, 71, 11);
        System.arraycopy("FAT32   ".getBytes("US-ASCII"), 0, bs, 82, 8);
        System.arraycopy(BootCode.VBR, 0, bs, 90, BootCode.VBR.length);
        bs[510] = 0x55; bs[511] = (byte) 0xAA;

        // ---- FSInfo ----
        byte[] fsinfo = new byte[512];
        put32(fsinfo, 0, 0x41615252L);      // "RRaA"
        put32(fsinfo, 484, 0x61417272L);    // "rrAa"
        put32(fsinfo, 488, clusters - 1);   // free clusters (root uses 1)
        put32(fsinfo, 492, 3);              // next free cluster
        fsinfo[510] = 0x55; fsinfo[511] = (byte) 0xAA;

        long p = PART_START;
        dev.writeSectors(p, bs, 0, 1);
        dev.writeSectors(p + 1, fsinfo, 0, 1);
        dev.writeSectors(p + 2, zero, 0, 1);          // sector 2 (part of backup set on some formatters)
        dev.writeSectors(p + 6, bs, 0, 1);            // backup boot
        dev.writeSectors(p + 7, fsinfo, 0, 1);        // backup FSInfo
        dev.writeSectors(p + 8, zero, 0, 1);

        // ---- FATs: zero them, first entries reserved + root cluster EOC ----
        byte[] fatHead = new byte[512];
        put32(fatHead, 0, 0x0FFFFFF8L);     // cluster 0: media
        put32(fatHead, 4, 0xFFFFFFFFL);     // cluster 1: EOC + clean flags
        put32(fatHead, 8, 0x0FFFFFFFL);     // cluster 2: root dir EOC
        byte[] zeros = new byte[512 * 64];
        for (int f = 0; f < nfats; f++) {
            long fatStart = p + reserved + f * fatSectors;
            dev.writeSectors(fatStart, fatHead, 0, 1);
            long remaining = fatSectors - 1, lba = fatStart + 1;
            while (remaining > 0) {
                int n = (int) Math.min(64, remaining);
                dev.writeSectors(lba, zeros, 0, n);
                lba += n; remaining -= n;
            }
        }

        // ---- Root directory cluster: volume label entry, rest zero ----
        long rootLba = p + reserved + nfats * fatSectors;
        byte[] root = new byte[512 * spc];
        System.arraycopy(volLabel.getBytes("US-ASCII"), 0, root, 0, 11);
        root[11] = 0x08; // volume label attribute
        dev.writeSectors(rootLba, root, 0, spc);

        dev.sync();
        Result r = new Result();
        r.partitionStart = p; r.partitionSectors = partSectors;
        r.totalBytes = partBytes; r.sectorsPerCluster = spc; r.fatSectors = (int) fatSectors;
        r.scheme = scheme; r.legacyBoot = legacyBoot;
        return r;
    }

    /** MBR with FLUX legacy boot code + one active FAT32 partition. */
    private static void writeMbr(BlockDevice dev, long totalSectors, long partSectors)
            throws IOException {
        byte[] mbr = new byte[512];
        System.arraycopy(BootCode.MBR, 0, mbr, 0, BootCode.MBR.length);
        int pe = 446;
        mbr[pe] = (byte) 0x80;              // bootable (active)
        mbr[pe + 1] = 0x00; mbr[pe + 2] = 0x02; mbr[pe + 3] = 0x00; // CHS start (dummy)
        mbr[pe + 4] = 0x0C;                 // FAT32 LBA
        mbr[pe + 5] = (byte) 0xFE; mbr[pe + 6] = (byte) 0xFF; mbr[pe + 7] = (byte) 0xFF; // CHS end
        put32(mbr, pe + 8, PART_START);
        put32(mbr, pe + 12, Math.min(partSectors, 0xFFFFFFFFL));
        mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
        dev.writeSectors(0, mbr, 0, 1);
        // wipe stale GPT header/entries after MBR, and any stale backup GPT
        // at the end of the disk, so firmware/tools are not confused
        byte[] zero = new byte[512 * 64];
        dev.writeSectors(1, zero, 0, 33);
        long tail = totalSectors - 33;
        if (tail > PART_START) dev.writeSectors(tail, zero, 0, 33);
    }

    /** Protective MBR + GPT header/entries + backup entries/header. */
    private static void writeGpt(BlockDevice dev, long totalSectors, long partSectors,
                                 String partName) throws IOException {
        long lastUsable = totalSectors - 34;
        long partLast = PART_START + partSectors - 1;

        // ---- Protective MBR ----
        byte[] mbr = new byte[512];
        int pe = 446;
        mbr[pe] = 0x00;                     // not bootable
        mbr[pe + 1] = 0x00; mbr[pe + 2] = 0x02; mbr[pe + 3] = 0x00;
        mbr[pe + 4] = (byte) 0xEE;          // GPT protective
        mbr[pe + 5] = (byte) 0xFF; mbr[pe + 6] = (byte) 0xFF; mbr[pe + 7] = (byte) 0xFF;
        put32(mbr, pe + 8, 1);
        put32(mbr, pe + 12, Math.min(totalSectors - 1, 0xFFFFFFFFL));
        mbr[510] = 0x55; mbr[511] = (byte) 0xAA;
        dev.writeSectors(0, mbr, 0, 1);

        // ---- Partition entries (128 entries x 128 bytes = 32 sectors) ----
        byte[] entries = new byte[128 * 128];
        putGuid(entries, 0, BASIC_DATA);
        putGuid(entries, 16, UUID.randomUUID());       // unique partition GUID
        put64(entries, 32, PART_START);                // first LBA
        put64(entries, 40, partLast);                  // last LBA
        put64(entries, 48, 0);                         // attributes
        String name = partName == null || partName.isEmpty() ? "WINDOWS" : partName;
        for (int i = 0; i < name.length() && i < 36; i++)
            put16(entries, 56 + i * 2, name.charAt(i)); // UTF-16LE name
        CRC32 ecrc = new CRC32();
        ecrc.update(entries, 0, entries.length);
        long entriesCrc = ecrc.getValue();

        UUID diskGuid = UUID.randomUUID();
        byte[] header = gptHeader(1, totalSectors - 1, 34, lastUsable, diskGuid, 2, entriesCrc);
        byte[] backupHeader = gptHeader(totalSectors - 1, 1, 34, lastUsable, diskGuid,
                totalSectors - 33, entriesCrc);

        dev.writeSectors(1, header, 0, 1);
        dev.writeSectors(2, entries, 0, 32);
        dev.writeSectors(totalSectors - 33, entries, 0, 32);   // backup entries
        dev.writeSectors(totalSectors - 1, backupHeader, 0, 1); // backup header
    }

    private static byte[] gptHeader(long myLba, long altLba, long firstUsable, long lastUsable,
                                    UUID diskGuid, long entriesLba, long entriesCrc) {
        byte[] h = new byte[512];
        System.arraycopy("EFI PART".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, h, 0, 8);
        put32(h, 8, 0x00010000L);           // revision 1.0
        put32(h, 12, 92);                   // header size
        // bytes 16..19 header CRC32, filled below with the field zeroed
        put64(h, 24, myLba);
        put64(h, 32, altLba);
        put64(h, 40, firstUsable);
        put64(h, 48, lastUsable);
        putGuid(h, 56, diskGuid);
        put64(h, 72, entriesLba);
        put32(h, 80, 128);                  // number of entries
        put32(h, 84, 128);                  // size of each entry
        put32(h, 88, entriesCrc);
        CRC32 crc = new CRC32();
        crc.update(h, 0, 92);
        put32(h, 16, crc.getValue());
        return h;
    }

    /**
     * Find the FAT32 partition start LBA on an already-formatted drive
     * (MBR entry or GPT first entry). Returns -1 if none found.
     */
    public static long detectPartitionStart(BlockDevice dev) throws IOException {
        byte[] sec = new byte[512];
        dev.readSectors(0, sec, 0, 1);
        if ((sec[510] & 0xFF) != 0x55 || (sec[511] & 0xFF) != 0xAA) return -1;
        int type = sec[446 + 4] & 0xFF;
        if (type == 0xEE) {
            dev.readSectors(1, sec, 0, 1);
            if (!"EFI PART".equals(new String(sec, 0, 8,
                    java.nio.charset.StandardCharsets.US_ASCII))) return -1;
            long entriesLba = get64(sec, 72);
            dev.readSectors(entriesLba, sec, 0, 1);
            return get64(sec, 32); // first entry first LBA
        }
        for (int i = 0; i < 4; i++) {
            int pe = 446 + i * 16;
            int t = sec[pe + 4] & 0xFF;
            if (t == 0x0B || t == 0x0C) return get32(sec, pe + 8);
        }
        return -1;
    }

    private static long get32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }
    private static long get64(byte[] b, int o) { return get32(b, o) | (get32(b, o + 4) << 32); }

    /**
     * Make BOOTMGR findable by legacy VBR boot code, which (like
     * Microsoft's) searches the root directory for the 8.3 name
     * "BOOTMGR    ". libaums creates files with an LFN entry plus a
     * mangled short name (e.g. BO0000~0), so after copying we rewrite
     * that short name to BOOTMGR and delete the LFN entry. Returns true
     * if a BOOTMGR entry (short or LFN) was found and normalised.
     */
    public static boolean fixBootmgrShortName(BlockDevice dev, long partStart)
            throws IOException {
        byte[] bs = new byte[512];
        dev.readSectors(partStart, bs, 0, 1);
        int spc = bs[13] & 0xFF;
        int reserved = (bs[14] & 0xFF) | ((bs[15] & 0xFF) << 8);
        int nfats = bs[16] & 0xFF;
        long fatSize = get32(bs, 36);
        long rootCluster = get32(bs, 44);
        long fatStart = partStart + reserved;
        long dataStart = fatStart + nfats * fatSize;

        byte[] sector = new byte[512];
        long cluster = rootCluster;
        boolean pendingLfn = false; // LFN entry was last in previous sector
        long pendingLba = -1;
        int guard = 0;
        while (cluster >= 2 && cluster < 0x0FFFFFF8L && guard++ < 100000) {
            long clusterLba = dataStart + (cluster - 2) * spc;
            for (int sIdx = 0; sIdx < spc; sIdx++) {
                long lba = clusterLba + sIdx;
                dev.readSectors(lba, sector, 0, 1);
                boolean dirty = false;
                for (int off = 0; off < 512; off += 32) {
                    int first = sector[off] & 0xFF;
                    if (first == 0x00) return false; // end of directory
                    if (pendingLfn) {
                        // this entry is the short entry for the BOOTMGR LFN
                        writeBootmgrName(sector, off);
                        dev.writeSectors(lba, sector, 0, 1);
                        if (pendingLba >= 0 && pendingLba != lba) {
                            byte[] prev = new byte[512];
                            dev.readSectors(pendingLba, prev, 0, 1);
                            prev[480] = (byte) 0xE5; // LFN was last entry
                            dev.writeSectors(pendingLba, prev, 0, 1);
                        }
                        return true;
                    }
                    if (first == 0xE5) continue;
                    int attr = sector[off + 11] & 0xFF;
                    if (attr == 0x0F) {
                        if (isBootmgrLfn(sector, off)) {
                            if (off == 480) { pendingLfn = true; pendingLba = lba; }
                            else {
                                sector[off] = (byte) 0xE5; // delete LFN entry
                                writeBootmgrName(sector, off + 32);
                                dev.writeSectors(lba, sector, 0, 1);
                                return true;
                            }
                        }
                        continue;
                    }
                    if (isBootmgrShort(sector, off)) return true; // already fine
                }
                if (dirty) dev.writeSectors(lba, sector, 0, 1);
            }
            // follow FAT chain
            long fatSector = fatStart + (cluster * 4) / 512;
            int fatOff = (int) ((cluster * 4) % 512);
            dev.readSectors(fatSector, sector, 0, 1);
            cluster = get32(sector, fatOff) & 0x0FFFFFFFL;
        }
        return false;
    }

    private static void writeBootmgrName(byte[] sector, int off) {
        byte[] name = "BOOTMGR    ".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, sector, off, 11);
    }

    private static boolean isBootmgrShort(byte[] sector, int off) {
        String want = "BOOTMGR    ";
        for (int i = 0; i < 11; i++)
            if (sector[off + i] != (byte) want.charAt(i)) return false;
        return true;
    }

    /** LFN entry whose long name is exactly BOOTMGR (7 chars + terminator). */
    private static boolean isBootmgrLfn(byte[] sector, int off) {
        // LFN char positions: 1,3,5,7,9 then 14,16,18,...
        int[] pos = {1, 3, 5, 7, 9, 14, 16};
        String want = "BOOTMGR";
        for (int i = 0; i < 7; i++) {
            int c = sector[off + pos[i]] & 0xFF;
            if (c >= 'a' && c <= 'z') c -= 32;
            if (c != want.charAt(i)) return false;
            if (sector[off + pos[i] + 1] != 0) return false; // UTF-16 high byte
        }
        // next char must be the 0x0000 terminator (offset 18)
        return sector[off + 18] == 0 && sector[off + 19] == 0;
    }

    /** Zero the first sectors (used before a raw ISO write so old tables vanish). */
    public static void wipeHead(BlockDevice dev, int sectors) throws IOException {
        byte[] zeros = new byte[512 * 64];
        long lba = 0; int left = sectors;
        while (left > 0) { int n = Math.min(64, left); dev.writeSectors(lba, zeros, 0, n); lba += n; left -= n; }
    }

    static byte[] zeros(int n) { byte[] b = new byte[n]; Arrays.fill(b, (byte) 0); return b; }
}
