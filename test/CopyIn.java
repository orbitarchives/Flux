import com.orbit.usbmaker.*;
import me.jahnen.libaums.fs.*;
import me.jahnen.libaums.partition.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Paths;

/** CopyIn img file name -- copy a local file into the FAT32 root via BotBlockDriver */
public class CopyIn {
    public static void main(String[] args) throws Exception {
        AdapterTest.FileBlockDevice dev = new AdapterTest.FileBlockDevice(new File(args[0]));
        long start = Fat32Formatter.detectPartitionStart(dev);
        Class<?> cls = Class.forName("com.orbit.usbmaker.BotBlockDriver");
        Constructor<?> ctor = cls.getDeclaredConstructor(BlockDevice.class);
        ctor.setAccessible(true);
        me.jahnen.libaums.driver.BlockDeviceDriver driver =
                (me.jahnen.libaums.driver.BlockDeviceDriver) ctor.newInstance(dev);
        PartitionTableEntry entry = new PartitionTableEntry(PartitionTypes.FAT32, (int) start, 1000000);
        FileSystem fs = FileSystemFactory.INSTANCE.createFileSystem(entry, new Partition(driver, entry));
        byte[] data = Files.readAllBytes(Paths.get(args[1]));
        UsbFile f = fs.getRootDirectory().createFile(args[2]);
        f.setLength(data.length);
        int chunk = fs.getChunkSize();
        for (int off = 0; off < data.length; off += chunk)
            f.write(off, ByteBuffer.wrap(data, off, Math.min(chunk, data.length - off)));
        f.flush(); f.close(); dev.close();
        System.out.println("copied " + args[2] + " " + data.length + " bytes at LBA " + start);
    }
}
