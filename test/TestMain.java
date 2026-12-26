import com.orbit.usbmaker.*;
import java.io.*;
import java.nio.file.*;

/** Desktop tests: format a disk image, split a WIM. Verified externally
 *  with fsck.fat / mtools / wimlib. */
public class TestMain {
    static class FileBlockDevice implements BlockDevice {
        final RandomAccessFile raf; final long sectors;
        FileBlockDevice(File f, long sizeBytes) throws IOException {
            raf = new RandomAccessFile(f, "rw");
            raf.setLength(sizeBytes);
            sectors = sizeBytes / 512;
        }
        public long sectorCount() { return sectors; }
        public void readSectors(long lba, byte[] buf, int off, int n) throws IOException {
            raf.seek(lba * 512); raf.readFully(buf, off, n * 512);
        }
        public void writeSectors(long lba, byte[] buf, int off, int n) throws IOException {
            raf.seek(lba * 512); raf.write(buf, off, n * 512);
        }
        public void sync() throws IOException { raf.getFD().sync(); }
        public void close() { try { raf.close(); } catch (IOException ignored) {} }
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("format")) {
            File img = new File(args[1]);
            long mb = Long.parseLong(args[2]);
            FileBlockDevice dev = new FileBlockDevice(img, mb * 1024 * 1024);
            int scheme = args.length > 3 && args[3].equals("gpt")
                    ? Fat32Formatter.SCHEME_GPT : Fat32Formatter.SCHEME_MBR;
            boolean legacy = args.length > 4 && args[4].equals("legacy");
            Fat32Formatter.Result r = Fat32Formatter.format(dev, "WINDOWS", scheme, legacy);
            System.out.println("detectPartitionStart=" + Fat32Formatter.detectPartitionStart(dev));
            dev.close();
            System.out.println("formatted: partStart=" + r.partitionStart
                    + " partSectors=" + r.partitionSectors + " spc=" + r.sectorsPerCluster
                    + " fatSectors=" + r.fatSectors);
        } else if (args[0].equals("fixbootmgr")) {
            RandomAccessFile raf = new RandomAccessFile(args[1], "rw");
            FileBlockDevice dev = new FileBlockDevice(new File(args[1]), raf.length());
            long start = Fat32Formatter.detectPartitionStart(dev);
            System.out.println("fixBootmgrShortName=" + Fat32Formatter.fixBootmgrShortName(dev, start));
            dev.close(); raf.close();
        } else if (args[0].equals("split")) {
            final RandomAccessFile raf = new RandomAccessFile(args[1], "r");
            long maxPart = Long.parseLong(args[3]) * 1024 * 1024;
            final Path outDir = Paths.get(args[2]);
            Files.createDirectories(outDir);
            WimSplitter.RandomSource src = new WimSplitter.RandomSource() {
                public long size() { try { return raf.length(); } catch (IOException e) { return -1; } }
                public void read(long off, byte[] buf, int o, int len) throws IOException {
                    synchronized (raf) { raf.seek(off); raf.readFully(buf, o, len); }
                }
            };
            final OutputStream[] cur = new OutputStream[1];
            int parts = WimSplitter.split(src, maxPart, new WimSplitter.PartFactory() {
                public WimSplitter.PartSink openPart(int idx, long size) throws IOException {
                    String name = idx == 0 ? "install.swm" : "install" + (idx + 1) + ".swm";
                    System.out.println("part " + name + " " + size);
                    cur[0] = new BufferedOutputStream(Files.newOutputStream(outDir.resolve(name)));
                    return (buf, off, len) -> cur[0].write(buf, off, len);
                }
                public void closePart(int idx) throws IOException { cur[0].close(); }
            }, null);
            System.out.println("parts=" + parts);
        } else if (args[0].equals("iso")) {
            final RandomAccessFile raf = new RandomAccessFile(args[1], "r");
            Iso9660 iso = Iso9660.open(Iso9660.fromRandomAccess(raf));
            System.out.println("joliet=" + iso.joliet);
            for (Iso9660.Entry e : iso.entries())
                System.out.println((e.directory ? "DIR  " : "FILE ") + e.path + " " + e.size);
        }
    }
}
