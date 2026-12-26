package com.orbit.usbmaker;

import java.io.IOException;

/** Raw sector access to a USB mass-storage device. Sector size is 512. */
public interface BlockDevice {
    int SECTOR = 512;
    long sectorCount() throws IOException;
    void readSectors(long lba, byte[] buf, int off, int sectors) throws IOException;
    void writeSectors(long lba, byte[] buf, int off, int sectors) throws IOException;
    void sync() throws IOException;
    void close();
}
