package com.orbit.usbmaker;

import java.io.IOException;
import java.nio.ByteBuffer;

import me.jahnen.libaums.driver.BlockDeviceDriver;

/**
 * Adapts FLUX's raw {@link BlockDevice} (UsbBot on Android, a file in
 * desktop tests) to libaums' BlockDeviceDriver, so libaums' FAT32 layer
 * can be mounted at a partition LBA FLUX already knows.
 *
 * This is what makes GPT possible: libaums 0.9.0 has no GPT parser, so
 * UsbMassStorageDevice.getPartitions() finds nothing on a GPT drive.
 * FLUX formatted the drive, so it supplies the partition entry itself
 * (Partition + FileSystemFactory) instead of discovering it.
 *
 * libaums semantics (verified against ByteBlockDevice bytecode):
 * Partition.read(byteOffset) converts to a block offset and calls
 * target.read(blockOffset, buffer). So read/write here take a BLOCK
 * offset, and the buffer may hold a non-multiple of 512 bytes.
 */
final class BotBlockDriver implements BlockDeviceDriver {
    private final BlockDevice dev;

    BotBlockDriver(BlockDevice dev) { this.dev = dev; }

    @Override public int getBlockSize() { return BlockDevice.SECTOR; }

    @Override public long getBlocks() {
        try { return dev.sectorCount(); } catch (IOException e) { return 0; }
    }

    @Override public void init() { /* device already open */ }

    @Override public void read(long blockOffset, ByteBuffer dest) throws IOException {
        int len = dest.remaining();
        int sectors = (len + BlockDevice.SECTOR - 1) / BlockDevice.SECTOR;
        byte[] tmp = new byte[sectors * BlockDevice.SECTOR];
        dev.readSectors(blockOffset, tmp, 0, sectors);
        dest.put(tmp, 0, len);
    }

    @Override public void write(long blockOffset, ByteBuffer src) throws IOException {
        int len = src.remaining();
        int sectors = (len + BlockDevice.SECTOR - 1) / BlockDevice.SECTOR;
        byte[] tmp = new byte[sectors * BlockDevice.SECTOR];
        if (len % BlockDevice.SECTOR != 0) {
            // read-modify-write the partial tail sector
            dev.readSectors(blockOffset, tmp, 0, sectors);
        }
        src.get(tmp, 0, len);
        dev.writeSectors(blockOffset, tmp, 0, sectors);
    }
}
