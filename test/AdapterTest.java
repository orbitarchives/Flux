import com.orbit.usbmaker.*;
import me.jahnen.libaums.fs.*;
import me.jahnen.libaums.partition.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.*;

/** Tests the exact app GPT copy path on desktop: BotBlockDriver over a
 *  file BlockDevice + Partition(entry) + FileSystemFactory, then
 *  create/write/read-back a 5 MB file. Usage: AdapterTest img lba sectors */
public class AdapterTest {
    static class FileBlockDevice implements BlockDevice {
        final RandomAccessFile raf; final long sectors;
        FileBlockDevice(File f) throws IOException {
            raf = new RandomAccessFile(f, "rw"); sectors = raf.length() / 512;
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
        FileBlockDevice dev = new FileBlockDevice(new File(args[0]));
        long start = Fat32Formatter.detectPartitionStart(dev);
        System.out.println("detectPartitionStart=" + start);
        // BotBlockDriver is package-private; construct reflectively like MainActivity does
        Class<?> cls = Class.forName("com.orbit.usbmaker.BotBlockDriver");
        Constructor<?> ctor = cls.getDeclaredConstructor(BlockDevice.class);
        ctor.setAccessible(true);
        me.jahnen.libaums.driver.BlockDeviceDriver driver =
                (me.jahnen.libaums.driver.BlockDeviceDriver) ctor.newInstance(dev);
        PartitionTableEntry entry = new PartitionTableEntry(PartitionTypes.FAT32,
                (int) start, Integer.parseInt(args[1]));
        Partition part = new Partition(driver, entry);
        FileSystem fs = FileSystemFactory.INSTANCE.createFileSystem(entry, part);
        System.out.println("fs label=" + fs.getVolumeLabel() + " free=" + fs.getFreeSpace());
        UsbFile root = fs.getRootDirectory();
        UsbFile file = root.createFile("BOOTMGR");
        int size = 5_000_000;
        file.setLength(size);
        byte[] data = new byte[size];
        new Random(7).nextBytes(data);
        int chunk = fs.getChunkSize();
        for (int off = 0; off < size; off += chunk) {
            int n = Math.min(chunk, size - off);
            file.write(off, ByteBuffer.wrap(data, off, n));
        }
        file.flush(); file.close();
        UsbFile root2 = fs.getRootDirectory();
        UsbFile found = null;
        for (UsbFile f : root2.listFiles()) if (f.getName().equalsIgnoreCase("bootmgr")) found = f;
        System.out.println("found=" + (found != null) + " len=" + (found == null ? -1 : found.getLength()));
        byte[] back = new byte[size];
        for (int off = 0; off < size; off += chunk) {
            int n = Math.min(chunk, size - off);
            found.read(off, ByteBuffer.wrap(back, off, n));
        }
        System.out.println("readback equal=" + Arrays.equals(data, back));
        dev.close();
    }
}
