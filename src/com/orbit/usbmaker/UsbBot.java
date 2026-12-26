package com.orbit.usbmaker;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Minimal USB Bulk-Only Transport + SCSI block driver: enough to read/write
 * raw sectors on a pendrive for formatting and for raw (Linux hybrid) ISO
 * writes. File copying afterwards is done by libaums.
 */
public final class UsbBot implements BlockDevice {

    private final UsbManager manager;
    private final UsbDevice device;
    private UsbDeviceConnection conn;
    private UsbInterface iface;
    private UsbEndpoint epIn, epOut;
    private int tag = 1;
    private long sectors = -1;
    private int blockSize = 512;

    public UsbBot(UsbManager manager, UsbDevice device) {
        this.manager = manager; this.device = device;
    }

    public static UsbInterface findMassStorageInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface in = d.getInterface(i);
            if (in.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                    && in.getInterfaceSubclass() == 6      // SCSI transparent
                    && in.getInterfaceProtocol() == 80)     // Bulk-Only
                return in;
        }
        return null;
    }

    public void open() throws IOException {
        iface = findMassStorageInterface(device);
        if (iface == null) throw new IOException("This USB device is not a mass-storage drive");
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint e = iface.getEndpoint(i);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) epIn = e; else epOut = e;
        }
        if (epIn == null || epOut == null) throw new IOException("USB bulk endpoints not found");
        conn = manager.openDevice(device);
        if (conn == null) throw new IOException("Could not open USB device (permission?)");
        if (!conn.claimInterface(iface, true)) throw new IOException("Could not claim USB interface");
        // Reset recovery + clear stalls, as the BOT spec recommends on start.
        conn.controlTransfer(0x21, 0xFF, 0, iface.getId(), null, 0, 5000);
        clearHalt(epIn); clearHalt(epOut);
        // Some drives need a moment / a TEST UNIT READY loop after power-up.
        for (int i = 0; i < 20; i++) {
            try { scsi(new byte[]{0x00, 0, 0, 0, 0, 0}, null, 0, false); break; }
            catch (IOException e) { sleep(250); if (i == 19) { /* continue anyway */ } }
        }
        readCapacity();
    }

    private void clearHalt(UsbEndpoint e) {
        conn.controlTransfer(0x02, 0x01, 0, e.getAddress(), null, 0, 5000);
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    /** Run one SCSI command. data may be null when dataLen==0. Returns bytes transferred. */
    private synchronized int scsi(byte[] cdb, byte[] data, int dataLen, boolean dataIn) throws IOException {
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(0x43425355);            // "USBC"
        cbw.putInt(tag);
        cbw.putInt(dataLen);
        cbw.put((byte) (dataIn ? 0x80 : 0x00));
        cbw.put((byte) 0);                 // LUN 0
        cbw.put((byte) cdb.length);
        cbw.put(cdb);
        int sent = conn.bulkTransfer(epOut, cbw.array(), 31, 10000);
        if (sent != 31) throw new IOException("USB command send failed (" + sent + ")");

        int transferred = 0;
        if (dataLen > 0) {
            if (dataIn) {
                while (transferred < dataLen) {
                    byte[] chunk = new byte[Math.min(65536, dataLen - transferred)];
                    int n = conn.bulkTransfer(epIn, chunk, chunk.length, 30000);
                    if (n < 0) { clearHalt(epIn); throw new IOException("USB read failed"); }
                    System.arraycopy(chunk, 0, data, transferred, n);
                    transferred += n;
                }
            } else {
                while (transferred < dataLen) {
                    int want = Math.min(65536, dataLen - transferred);
                    byte[] chunk = new byte[want];
                    System.arraycopy(data, transferred, chunk, 0, want);
                    int n = conn.bulkTransfer(epOut, chunk, want, 30000);
                    if (n < 0) { clearHalt(epOut); throw new IOException("USB write failed"); }
                    transferred += n;
                }
            }
        }
        byte[] csw = new byte[13];
        int n = conn.bulkTransfer(epIn, csw, 13, 10000);
        if (n != 13) { clearHalt(epIn); n = conn.bulkTransfer(epIn, csw, 13, 10000); }
        if (n != 13) throw new IOException("USB status read failed");
        ByteBuffer bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(0) != 0x53425355) throw new IOException("Bad USB status signature"); // "USBS"
        int status = csw[12] & 0xFF;
        tag++;
        if (status != 0) {
            requestSense();
            throw new IOException("Drive reported an error (SCSI status " + status + ")");
        }
        return transferred;
    }

    private void requestSense() {
        try {
            byte[] sense = new byte[18];
            byte[] cdb = {0x03, 0, 0, 0, 18, 0};
            // best-effort, ignore result; this clears the error condition
            ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
            cbw.putInt(0x43425355); cbw.putInt(tag++); cbw.putInt(18);
            cbw.put((byte) 0x80); cbw.put((byte) 0); cbw.put((byte) 6); cbw.put(cdb);
            conn.bulkTransfer(epOut, cbw.array(), 31, 5000);
            conn.bulkTransfer(epIn, sense, 18, 5000);
            conn.bulkTransfer(epIn, new byte[13], 13, 5000);
        } catch (Exception ignored) {}
    }

    private void readCapacity() throws IOException {
        byte[] data = new byte[8];
        scsi(new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, data, 8, true);
        long lastLba = ((data[0] & 0xFFL) << 24) | ((data[1] & 0xFFL) << 16)
                | ((data[2] & 0xFFL) << 8) | (data[3] & 0xFFL);
        blockSize = ((data[4] & 0xFF) << 24) | ((data[5] & 0xFF) << 16)
                | ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        if (blockSize != 512) throw new IOException("Unsupported sector size: " + blockSize);
        sectors = lastLba + 1;
    }

    public long sectorCount() { return sectors; }

    public void readSectors(long lba, byte[] buf, int off, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int n = Math.min(256, count - done); // 128 KiB per command
            byte[] data = new byte[n * 512];
            byte[] cdb = new byte[10];
            cdb[0] = 0x28; // READ(10)
            put32be(cdb, 2, lba + done);
            cdb[7] = (byte) (n >> 8); cdb[8] = (byte) n;
            scsi(cdb, data, data.length, true);
            System.arraycopy(data, 0, buf, off + done * 512, data.length);
            done += n;
        }
    }

    public void writeSectors(long lba, byte[] buf, int off, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int n = Math.min(256, count - done);
            byte[] data = new byte[n * 512];
            System.arraycopy(buf, off + done * 512, data, 0, data.length);
            byte[] cdb = new byte[10];
            cdb[0] = 0x2A; // WRITE(10)
            put32be(cdb, 2, lba + done);
            cdb[7] = (byte) (n >> 8); cdb[8] = (byte) n;
            scsi(cdb, data, data.length, false);
            done += n;
        }
    }

    private static void put32be(byte[] b, int o, long v) {
        b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v;
    }

    public void sync() {
        try { scsi(new byte[]{0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0}, null, 0, false); }
        catch (Exception ignored) {}
    }

    public void close() {
        try { if (conn != null && iface != null) conn.releaseInterface(iface); } catch (Exception ignored) {}
        try { if (conn != null) conn.close(); } catch (Exception ignored) {}
        conn = null;
    }
}
