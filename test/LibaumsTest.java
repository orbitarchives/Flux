import me.jahnen.libaums.driver.file.FileBlockDeviceDriver;
import me.jahnen.libaums.fs.*;
import me.jahnen.libaums.partition.*;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.*;

public class LibaumsTest {
    public static void main(String[] args) throws Exception {
        FileBlockDeviceDriver dev = new FileBlockDeviceDriver(new File(args[0]));
        dev.init();
        System.out.println("blocks=" + dev.getBlocks() + " blockSize=" + dev.getBlockSize());
        PartitionTableEntry e;
        if (args.length > 1) {
            // explicit partition LBA (GPT: libaums has no GPT parser, FLUX
            // supplies the LBA it formatted, exactly like the app does)
            e = new PartitionTableEntry(PartitionTypes.FAT32,
                    Integer.parseInt(args[1]), Integer.parseInt(args[2]));
            System.out.println("explicit entry lba=" + args[1]);
        } else {
            PartitionTable pt = PartitionTableFactory.INSTANCE.createPartitionTable(dev);
            System.out.println("partitions=" + pt.getPartitionTableEntries().size());
            e = pt.getPartitionTableEntries().get(0);
        }
        System.out.println("type=" + e.getPartitionType() + " lba=" + e.getLogicalBlockAddress() + " sectors=" + e.getTotalNumberOfSectors());
        Partition part = new Partition(dev, e);
        FileSystem fs = FileSystemFactory.INSTANCE.createFileSystem(e, part);
        System.out.println("fs type=" + fs.getType() + " label=" + fs.getVolumeLabel() + " free=" + fs.getFreeSpace() + " chunk=" + fs.getChunkSize());
        UsbFile root = fs.getRootDirectory();
        for (UsbFile f : root.listFiles()) System.out.println("root: " + f.getName() + " dir=" + f.isDirectory() + " len=" + f.getLength());
        UsbFile dir = root.createDirectory("sources");
        UsbFile file = dir.createFile("install.swm");
        int size = 5_000_000;
        file.setLength(size);
        byte[] data = new byte[size];
        new Random(42).nextBytes(data);
        int chunk = fs.getChunkSize();
        for (int off = 0; off < size; off += chunk) {
            int n = Math.min(chunk, size - off);
            file.write(off, ByteBuffer.wrap(data, off, n));
        }
        file.flush(); file.close();
        // read back
        UsbFile root2 = fs.getRootDirectory();
        UsbFile found = null;
        for (UsbFile f : root2.listFiles()) if (f.getName().equals("sources"))
            for (UsbFile g : f.listFiles()) if (g.getName().equals("install.swm")) found = g;
        System.out.println("found=" + (found != null) + " len=" + (found == null ? -1 : found.getLength()));
        byte[] back = new byte[size];
        for (int off = 0; off < size; off += chunk) {
            int n = Math.min(chunk, size - off);
            ByteBuffer bb = ByteBuffer.wrap(back, off, n);
            found.read(off, bb);
        }
        System.out.println("readback equal=" + Arrays.equals(data, back));
    }
}
