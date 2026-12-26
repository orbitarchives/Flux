package com.orbit.usbmaker;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import me.jahnen.libaums.driver.BlockDeviceDriver;
import me.jahnen.libaums.fs.FileSystem;
import me.jahnen.libaums.fs.FileSystemFactory;
import me.jahnen.libaums.fs.UsbFile;
import me.jahnen.libaums.partition.Partition;
import me.jahnen.libaums.partition.PartitionTableEntry;
import me.jahnen.libaums.partition.PartitionTypes;

/**
 * FLUX — Boot Beyond Limits.
 * Create bootable USB drives directly from your Android device.
 * Windows ISO: FAT32 format (MBR or GPT) + file copy + install.wim .swm
 * split, keeping the ISO's signed UEFI bootloader; MBR drives also carry
 * FLUX legacy boot code (MBR + FAT32 VBR -> BOOTMGR) and dual-boot.
 * Legacy BIOS requires MBR. Linux hybrid ISO: raw write.
 * Designed & Developed by Srijon Ghosh. An Orbit Archives Product.
 */
public class MainActivity extends Activity {

    private static final int REQ_ISO = 42;
    private static final String ACTION_USB_PERMISSION = "com.orbit.usbmaker.USB_PERMISSION";
    private static final long FAT32_MAX = 0xFFFFFFFFL;
    private static final long SWM_PART = 3800L * 1024 * 1024;

    // FLUX palette — dark premium, cyan accent from the logo
    private static final int TEXT = 0xFFF4F7FA, MUTED = 0xFF9FB3C8,
            CYAN = 0xFF00E5FF, TEAL = 0xFF00B8D9, DANGER = 0xFFFF6B81,
            GLASS = 0x1AFFFFFF, GLASS_STROKE = 0x33FFFFFF;

    private TextView isoLabel, usbLabel, modeLabel, statusLabel, logView;
    private TextView readSpeed, writeSpeed, etaLabel, pctLabel, shaLabel;
    private ProgressBar progress;
    private Button startBtn, cancelBtn, verifyBtn;
    private ScrollView logScroll;
    private LinearLayout advancedBox;
    private boolean advanced;
    // Boot configuration selection
    private boolean legacyBoot;   // false = UEFI, true = Legacy BIOS
    private boolean gptScheme;    // false = MBR, true = GPT (UEFI only)
    private TextView uefiChip, legacyChip, mbrChip, gptChip, bootNote;
    private String isoExtra = "";

    private Uri isoUri;
    private String isoName;
    private long isoSize = -1;
    private IsoKind isoKind = IsoKind.UNKNOWN;
    private UsbDevice usbDevice;
    private volatile boolean working, cancelRequested;
    private UsbManager usbManager;

    // live speed counters (real bytes moved by the engine)
    private final AtomicLong readBytes = new AtomicLong();
    private final AtomicLong writeBytes = new AtomicLong();
    private volatile long workStartMs;
    private volatile int workPermille;

    private enum IsoKind { UNKNOWN, WINDOWS, LINUX_RAW }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (granted && d != null) { usbDevice = d; refreshUsbLabel(); log("USB permission granted ✓"); }
                else log("USB permission denied ✗");
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
                log("USB drive connected");
                pickUsb();
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d != null && usbDevice != null && d.getDeviceId() == usbDevice.getDeviceId()) {
                    usbDevice = null; refreshUsbLabel(); log("USB drive removed");
                }
            }
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        usbManager = (UsbManager) getSystemService(USB_SERVICE);
        buildUi();
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_USB_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbReceiver, f);
        pickUsb();
        log("FLUX ready. Boot Beyond Limits.");
    }

    @Override protected void onDestroy() {
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable glass() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(GLASS); g.setCornerRadius(dp(24));
        g.setStroke(1, GLASS_STROKE);
        return g;
    }

    private TextView label(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        else t.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        return t;
    }

    private Button primaryButton(String s) {
        Button b = new Button(this);
        b.setText(s); b.setTextColor(0xFF001318); b.setTextSize(16);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{CYAN, TEAL});
        g.setCornerRadius(dp(18));
        b.setBackground(g);
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        return b;
    }

    private Button glassButton(String s) {
        Button b = new Button(this);
        b.setText(s); b.setTextColor(TEXT); b.setTextSize(15); b.setAllCaps(false);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x22FFFFFF); g.setCornerRadius(dp(18));
        g.setStroke(1, GLASS_STROKE);
        b.setBackground(g);
        b.setPadding(dp(16), dp(12), dp(16), dp(12));
        return b;
    }

    private LinearLayout card(String title, String subtitle) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(glass());
        l.setPadding(dp(20), dp(18), dp(20), dp(18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, 0, 0, dp(14));
        l.setLayoutParams(lp);
        TextView t = label(title, 17, TEXT, true);
        l.addView(t);
        if (subtitle != null) {
            TextView s = label(subtitle, 13, MUTED, false);
            s.setPadding(0, dp(2), 0, 0);
            l.addView(s);
        }
        return l;
    }

    private TextView chip(String s, boolean selected, boolean enabled) {
        TextView t = label(s, 13, selected ? 0xFF001318 : (enabled ? TEXT : MUTED), true);
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        if (selected) g.setColor(CYAN);
        else { g.setColor(0x14FFFFFF); g.setStroke(1, GLASS_STROKE); }
        t.setBackground(g);
        t.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        t.setLayoutParams(lp);
        return t;
    }

    private void styleChip(TextView t, boolean selected) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(14));
        if (selected) { g.setColor(CYAN); t.setTextColor(0xFF001318); }
        else { g.setColor(0x14FFFFFF); g.setStroke(1, GLASS_STROKE); t.setTextColor(TEXT); }
        t.setBackground(g);
    }

    private void refreshBootChips() {
        styleChip(uefiChip, !legacyBoot);
        styleChip(legacyChip, legacyBoot);
        styleChip(mbrChip, !gptScheme);
        styleChip(gptChip, gptScheme);
        uefiChip.setText(!legacyBoot ? "UEFI \u2713" : "UEFI");
        legacyChip.setText(legacyBoot ? "Legacy BIOS \u2713" : "Legacy BIOS");
        mbrChip.setText(!gptScheme ? "MBR \u2713" : "MBR");
        gptChip.setText(gptScheme ? "GPT \u2713" : "GPT");
        refreshModeLabel();
    }

    private void refreshModeLabel() {
        if (modeLabel == null) return;
        if (isoKind == IsoKind.WINDOWS) {
            modeLabel.setText("\uD83E\uDE9F Windows \u00B7 " + (legacyBoot ? "Legacy BIOS" : "UEFI")
                    + " \u00B7 " + (gptScheme ? "GPT" : "MBR") + " \u00B7 FAT32"
                    + (isoExtra.isEmpty() ? "" : "\n" + isoExtra));
        } else if (isoKind == IsoKind.LINUX_RAW) {
            modeLabel.setText("\uD83D\uDC27 Raw image \u00B7 sector-by-sector write\n(For Linux hybrid ISOs)");
        }
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setPadding(0, dp(10), 0, 0);
        return l;
    }

    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(0xFF02070D);
        ImageView bg = new ImageView(this);
        int bgId = getResources().getIdentifier("flux_bg", "drawable", getPackageName());
        if (bgId != 0) bg.setImageResource(bgId);
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(bg, new FrameLayout.LayoutParams(-1, -1));

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(36), dp(20), dp(36));
        scroll.addView(root);
        frame.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        // Header: logo + FLUX
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        int logoId = getResources().getIdentifier("flux_logo", "drawable", getPackageName());
        if (logoId != 0) logo.setImageResource(logoId);
        GradientDrawable lg = new GradientDrawable();
        lg.setColor(Color.BLACK); lg.setCornerRadius(dp(16));
        lg.setStroke(1, GLASS_STROKE);
        logo.setBackground(lg);
        logo.setClipToOutline(true);
        head.addView(logo, new LinearLayout.LayoutParams(dp(58), dp(58)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(14), 0, 0, 0);
        TextView title = label("FLUX", 34, TEXT, true);
        title.setLetterSpacing(0.18f);
        titles.addView(title);
        titles.addView(label("Boot Beyond Limits.", 14, CYAN, false));
        head.addView(titles);
        root.addView(head);

        TextView shortDesc = label("Create bootable USB drives directly from your Android device.",
                14, MUTED, false);
        shortDesc.setPadding(0, dp(14), 0, dp(20));
        root.addView(shortDesc);

        // Mode toggle
        LinearLayout modeRow = row();
        modeRow.setPadding(0, 0, 0, dp(14));
        final TextView simpleChip = chip("Simple", true, true);
        final TextView advChip = chip("Advanced", false, true);
        modeRow.addView(simpleChip); modeRow.addView(advChip);
        root.addView(modeRow);

        // Select Image
        LinearLayout c1 = card("Select Image", "Choose an ISO or IMG file.");
        isoLabel = label("No image selected", 15, MUTED, false);
        isoLabel.setPadding(0, dp(12), 0, dp(12));
        c1.addView(isoLabel);
        Button pick = primaryButton("Select Image");
        pick.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_ISO);
        });
        c1.addView(pick);
        root.addView(c1);

        // Select Drive
        LinearLayout c2 = card("Select Drive", "Connect your USB drive via OTG.");
        usbLabel = label("No drive detected — connect via OTG", 15, MUTED, false);
        usbLabel.setPadding(0, dp(12), 0, dp(12));
        c2.addView(usbLabel);
        Button rescan = glassButton("Detect Drive");
        rescan.setOnClickListener(v -> pickUsb());
        c2.addView(rescan);
        root.addView(c2);

        // Boot Configuration
        LinearLayout c3 = card("Boot Configuration", "Customize your boot settings.");
        modeLabel = label("Select an image — FLUX detects the type automatically.", 14, MUTED, false);
        modeLabel.setPadding(0, dp(12), 0, 0);
        c3.addView(modeLabel);
        LinearLayout r1 = row();
        uefiChip = chip("UEFI ✓", true, true);
        legacyChip = chip("Legacy BIOS", false, true);
        r1.addView(uefiChip); r1.addView(legacyChip);
        c3.addView(r1);
        LinearLayout r2 = row();
        mbrChip = chip("MBR ✓", true, true);
        gptChip = chip("GPT", false, true);
        r2.addView(mbrChip); r2.addView(gptChip);
        c3.addView(r2);
        bootNote = label("UEFI + MBR also boots on legacy BIOS (dual-boot).", 12, MUTED, false);
        bootNote.setPadding(0, dp(10), 0, 0);
        c3.addView(bootNote);
        uefiChip.setOnClickListener(v -> {
            legacyBoot = false;
            bootNote.setText(gptScheme ? "UEFI + GPT: for modern PCs."
                    : "UEFI + MBR also boots on legacy BIOS (dual-boot).");
            refreshBootChips();
        });
        legacyChip.setOnClickListener(v -> {
            legacyBoot = true;
            if (gptScheme) {
                gptScheme = false;
                bootNote.setText("Legacy BIOS cannot boot Windows from GPT \u2014 scheme set to MBR.");
                log("Legacy BIOS needs MBR \u2014 partition scheme set to MBR");
            } else {
                bootNote.setText("Legacy BIOS + MBR: for older PCs. BOOTMGR boot code included.");
            }
            refreshBootChips();
        });
        mbrChip.setOnClickListener(v -> {
            gptScheme = false;
            bootNote.setText(legacyBoot ? "Legacy BIOS + MBR: for older PCs. BOOTMGR boot code included."
                    : "UEFI + MBR also boots on legacy BIOS (dual-boot).");
            refreshBootChips();
        });
        gptChip.setOnClickListener(v -> {
            gptScheme = true;
            if (legacyBoot) {
                legacyBoot = false;
                bootNote.setText("Legacy BIOS cannot boot Windows from GPT \u2014 boot mode set to UEFI.");
                log("GPT needs UEFI \u2014 boot mode set to UEFI");
            } else {
                bootNote.setText("UEFI + GPT: for modern PCs.");
            }
            refreshBootChips();
        });
        TextView warn = label("⚠ Flashing erases everything on the drive.", 13, DANGER, true);
        warn.setPadding(0, dp(14), 0, 0);
        c3.addView(warn);
        root.addView(c3);

        // Advanced box
        advancedBox = new LinearLayout(this);
        advancedBox.setOrientation(LinearLayout.VERTICAL);
        advancedBox.setVisibility(View.GONE);
        LinearLayout cAdv = card("Integrity", "Verify your image and drive.");
        shaLabel = label("SHA-256: not computed yet", 12, MUTED, false);
        shaLabel.setTypeface(Typeface.MONOSPACE);
        shaLabel.setPadding(0, dp(10), 0, dp(12));
        cAdv.addView(shaLabel);
        Button shaBtn = glassButton("Compute ISO SHA-256");
        shaBtn.setOnClickListener(v -> computeSha());
        cAdv.addView(shaBtn);
        verifyBtn = glassButton("Verify Drive");
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-1, -2);
        vlp.setMargins(0, dp(10), 0, 0);
        verifyBtn.setLayoutParams(vlp);
        verifyBtn.setOnClickListener(v -> verifyDrive());
        cAdv.addView(verifyBtn);
        advancedBox.addView(cAdv);
        root.addView(advancedBox);

        simpleChip.setOnClickListener(v -> setAdvanced(false, simpleChip, advChip));
        advChip.setOnClickListener(v -> setAdvanced(true, simpleChip, advChip));

        // Flash
        startBtn = primaryButton("⚡  Flash Now");
        startBtn.setTextSize(18);
        startBtn.setOnClickListener(v -> confirmStart());
        root.addView(startBtn);

        cancelBtn = glassButton("Cancel");
        cancelBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.setMargins(0, dp(10), 0, 0);
        cancelBtn.setLayoutParams(clp);
        cancelBtn.setOnClickListener(v -> { cancelRequested = true; log("Cancelling…"); });
        root.addView(cancelBtn);

        // Progress glass card: % + bar + speeds + ETA
        LinearLayout cProg = card("Progress", null);
        LinearLayout.LayoutParams plp2 = new LinearLayout.LayoutParams(-1, -2);
        plp2.setMargins(0, dp(14), 0, dp(14));
        cProg.setLayoutParams(plp2);
        pctLabel = label("0%", 30, CYAN, true);
        pctLabel.setGravity(Gravity.CENTER);
        pctLabel.setPadding(0, dp(6), 0, 0);
        cProg.addView(pctLabel);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.getProgressDrawable().setTint(CYAN);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, dp(10));
        plp.setMargins(0, dp(10), 0, dp(4));
        progress.setLayoutParams(plp);
        cProg.addView(progress);
        statusLabel = label("Ready", 14, TEXT, true);
        statusLabel.setGravity(Gravity.CENTER);
        cProg.addView(statusLabel);
        LinearLayout speeds = row();
        readSpeed = label("READ\n0.0 MB/s", 15, TEXT, true);
        readSpeed.setGravity(Gravity.CENTER);
        readSpeed.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        writeSpeed = label("WRITE\n0.0 MB/s", 15, CYAN, true);
        writeSpeed.setGravity(Gravity.CENTER);
        writeSpeed.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        etaLabel = label("ETA\n—", 15, TEXT, true);
        etaLabel.setGravity(Gravity.CENTER);
        etaLabel.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        speeds.addView(readSpeed); speeds.addView(writeSpeed); speeds.addView(etaLabel);
        cProg.addView(speeds);
        root.addView(cProg);

        // Log
        logView = label("", 12, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logScroll = new ScrollView(this);
        logScroll.setBackground(glass());
        logScroll.setPadding(dp(16), dp(12), dp(16), dp(12));
        logScroll.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(180)));
        logScroll.addView(logView);
        root.addView(logScroll);

        // About
        LinearLayout about = card("About", null);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, -2);
        alp.setMargins(0, dp(14), 0, 0);
        about.setLayoutParams(alp);
        TextView ab = label("FLUX\nVersion 1.0.0\n\nDesigned & Developed by Srijon Ghosh\n"
                + "An Orbit Archives Product\n\nBuilt for simplicity. Engineered for performance.\n\n"
                + "© 2026 Orbit Archives. All rights reserved.", 13, MUTED, false);
        ab.setPadding(0, dp(8), 0, 0);
        about.addView(ab);
        root.addView(about);

        setContentView(frame);
    }

    private void setAdvanced(boolean adv, TextView simpleChip, TextView advChip) {
        advanced = adv;
        advancedBox.setVisibility(adv ? View.VISIBLE : View.GONE);
        // restyle chips
        GradientDrawable on = new GradientDrawable(); on.setCornerRadius(dp(14)); on.setColor(CYAN);
        GradientDrawable off = new GradientDrawable(); off.setCornerRadius(dp(14));
        off.setColor(0x14FFFFFF); off.setStroke(1, GLASS_STROKE);
        simpleChip.setBackground(adv ? off : on);
        simpleChip.setTextColor(adv ? TEXT : 0xFF001318);
        advChip.setBackground(adv ? on : off);
        advChip.setTextColor(adv ? 0xFF001318 : TEXT);
    }

    private void log(final String s) {
        runOnUiThread(() -> {
            logView.append(s + "\n");
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void status(final String s, final int permille) {
        if (permille >= 0) workPermille = permille;
        runOnUiThread(() -> {
            statusLabel.setText(s);
            if (permille >= 0) {
                progress.setProgress(permille);
                pctLabel.setText((permille / 10) + "%");
            }
        });
    }

    private static String human(long bytes) {
        if (bytes < 0) return "?";
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double v = bytes; int i = 0;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        return String.format(Locale.US, "%.1f %s", v, u[i]);
    }

    /** Live READ/WRITE speed + ETA ticker, from real engine byte counters. */
    private void startSpeedTicker() {
        new Thread(() -> {
            long lastR = 0, lastW = 0, lastT = System.currentTimeMillis();
            while (working) {
                try { Thread.sleep(500); } catch (InterruptedException e) { break; }
                long now = System.currentTimeMillis();
                long r = readBytes.get(), w = writeBytes.get();
                double dt = Math.max(1, now - lastT) / 1000.0;
                final double rMbps = (r - lastR) / dt / (1024.0 * 1024);
                final double wMbps = (w - lastW) / dt / (1024.0 * 1024);
                lastR = r; lastW = w; lastT = now;
                final String eta;
                int p = workPermille;
                if (p > 20 && p < 1000) {
                    long elapsed = now - workStartMs;
                    long remain = elapsed * (1000 - p) / p;
                    eta = remain > 60000 ? (remain / 60000) + "m " + ((remain % 60000) / 1000) + "s"
                            : (remain / 1000) + "s";
                } else eta = "—";
                runOnUiThread(() -> {
                    readSpeed.setText(String.format(Locale.US, "READ\n%.1f MB/s", rMbps));
                    writeSpeed.setText(String.format(Locale.US, "WRITE\n%.1f MB/s", wMbps));
                    etaLabel.setText("ETA\n" + eta);
                });
            }
            runOnUiThread(() -> {
                readSpeed.setText("READ\n0.0 MB/s");
                writeSpeed.setText("WRITE\n0.0 MB/s");
                etaLabel.setText("ETA\n—");
            });
        }).start();
    }

    // ---------- ISO picking ----------
    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_ISO || res != RESULT_OK || data == null || data.getData() == null) return;
        isoUri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(isoUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {}
        isoName = "ISO file"; isoSize = -1;
        try (Cursor c = getContentResolver().query(isoUri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0) isoName = c.getString(ni);
                if (si >= 0 && !c.isNull(si)) isoSize = c.getLong(si);
            }
        } catch (Exception ignored) {}
        isoLabel.setText(isoName + "  ·  " + human(isoSize));
        isoLabel.setTextColor(TEXT);
        shaLabel.setText("SHA-256: not computed yet");
        log("Image: " + isoName + " (" + human(isoSize) + ")");
        detectIsoKind();
    }

    private FileChannel openIsoChannel(ParcelFileDescriptor[] holder) throws IOException {
        ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(isoUri, "r");
        if (pfd == null) throw new IOException("Could not open the ISO file");
        holder[0] = pfd;
        return new FileInputStream(pfd.getFileDescriptor()).getChannel();
    }

    private void detectIsoKind() {
        new Thread(() -> {
            try {
                ParcelFileDescriptor[] holder = new ParcelFileDescriptor[1];
                FileChannel ch = openIsoChannel(holder);
                try {
                    Iso9660 iso = Iso9660.open(Iso9660.fromFileChannel(ch));
                    boolean win = (iso.has("sources/install.wim") || iso.has("sources/install.esd"))
                            && (iso.has("efi/boot/bootx64.efi") || iso.has("bootmgr"));
                    if (win) {
                        isoKind = IsoKind.WINDOWS;
                        Iso9660.Entry wim = iso.find("sources/install.wim");
                        Iso9660.Entry esd = iso.find("sources/install.esd");
                        long imgSize = wim != null ? wim.size : (esd != null ? esd.size : 0);
                        String extra = imgSize > FAT32_MAX
                                ? "Install image " + human(imgSize) + " → split into .swm parts (FAT32 limit)"
                                : "Install image " + human(imgSize);
                        isoExtra = extra;
                        runOnUiThread(this::refreshModeLabel);
                        log("Windows ISO detected ✓ " + extra);
                    } else {
                        isoKind = IsoKind.LINUX_RAW;
                        runOnUiThread(this::refreshModeLabel);
                        log("No Windows structure found → raw write mode");
                    }
                } finally { ch.close(); holder[0].close(); }
            } catch (Exception e) {
                isoKind = IsoKind.LINUX_RAW;
                runOnUiThread(this::refreshModeLabel);
                log("Could not read ISO structure (" + e.getMessage() + ") → raw mode");
            }
        }).start();
    }

    private void computeSha() {
        if (isoUri == null) { toast("Select an image first"); return; }
        if (working) return;
        shaLabel.setText("SHA-256: computing…");
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(isoUri)) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[1024 * 1024];
                int n; long done = 0;
                while ((n = in.read(buf)) > 0) { md.update(buf, 0, n); done += n; }
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
                final String hex = sb.toString();
                runOnUiThread(() -> shaLabel.setText("SHA-256:\n" + hex));
                log("ISO SHA-256 (" + human(done) + "): " + hex);
            } catch (Exception e) {
                runOnUiThread(() -> shaLabel.setText("SHA-256: failed — " + e.getMessage()));
            }
        }).start();
    }

    // ---------- USB ----------
    private void pickUsb() {
        Map<String, UsbDevice> map = usbManager.getDeviceList();
        UsbDevice found = null;
        for (UsbDevice d : map.values()) {
            if (UsbBot.findMassStorageInterface(d) != null) { found = d; break; }
        }
        if (found == null) {
            usbDevice = null; refreshUsbLabel();
            log("No mass-storage drive found. Connect a USB drive via OTG and try again.");
            return;
        }
        usbDevice = found;
        refreshUsbLabel();
        if (!usbManager.hasPermission(found)) {
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()), flags);
            usbManager.requestPermission(found, pi);
            log("USB permission requested — tap Allow");
        } else {
            log("Drive ready ✓ " + deviceName(found));
        }
    }

    private String deviceName(UsbDevice d) {
        String n = null;
        try { n = d.getProductName(); } catch (Exception ignored) {}
        if (n == null || n.trim().isEmpty()) n = "USB Drive";
        return n + String.format(Locale.US, " (%04x:%04x)", d.getVendorId(), d.getProductId());
    }

    private void refreshUsbLabel() {
        runOnUiThread(() -> {
            usbLabel.setText(usbDevice == null
                    ? "No drive detected — connect via OTG"
                    : "💾 " + deviceName(usbDevice)
                            + (usbManager.hasPermission(usbDevice) ? " · permission ✓" : " · permission needed"));
            usbLabel.setTextColor(usbDevice == null ? MUTED : TEXT);
        });
    }

    // ---------- Work ----------
    private void confirmStart() {
        if (working) return;
        if (isoUri == null) { toast("Select an image first"); return; }
        if (usbDevice == null) { toast("Connect a USB drive first"); pickUsb(); return; }
        if (!usbManager.hasPermission(usbDevice)) { toast("Grant USB permission"); pickUsb(); return; }
        new AlertDialog.Builder(this)
                .setTitle("⚠ Erase drive?")
                .setMessage("Everything on " + deviceName(usbDevice) + " will be erased and replaced with "
                        + isoName + ".\n\nContinue?")
                .setPositiveButton("Flash Now", (d, w) -> startWork())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    private void startWork() {
        working = true; cancelRequested = false;
        readBytes.set(0); writeBytes.set(0);
        workStartMs = System.currentTimeMillis(); workPermille = 0;
        startBtn.setEnabled(false);
        cancelBtn.setVisibility(View.VISIBLE);
        progress.setProgress(0);
        startSpeedTicker();
        new Thread(() -> {
            try {
                if (isoKind == IsoKind.WINDOWS) makeWindows();
                else makeRaw();
                status("Flash Complete — Your bootable drive is ready. ⚡", 1000);
                log("⚡ Flash Complete — Your bootable drive is ready.");
                if (isoKind == IsoKind.WINDOWS)
                    log("Remove the drive, plug it into the PC, and pick "
                            + (legacyBoot ? "USB (legacy BIOS)" : "UEFI USB") + " in the boot menu.");
                else
                    log("Remove the drive, plug it into the PC, and pick USB in the boot menu.");
            } catch (Exception e) {
                if (cancelRequested) { status("Cancelled", -1); log("✗ Cancelled. Reformat the drive before using it."); }
                else { status("❌ Error", -1); log("❌ Error: " + e.getMessage()); }
            } finally {
                working = false;
                runOnUiThread(() -> { startBtn.setEnabled(true); cancelBtn.setVisibility(View.GONE); });
            }
        }).start();
    }

    private void checkCancel() throws IOException {
        if (cancelRequested) throw new IOException("cancelled");
    }

    /** Verify Drive: read-back check against the selected image. */
    private void verifyDrive() {
        if (working) return;
        if (isoUri == null) { toast("Select an image first"); return; }
        if (usbDevice == null || !usbManager.hasPermission(usbDevice)) {
            toast("Connect a drive and grant permission"); pickUsb(); return;
        }
        working = true; cancelRequested = false;
        readBytes.set(0); writeBytes.set(0);
        workStartMs = System.currentTimeMillis(); workPermille = 0;
        cancelBtn.setVisibility(View.VISIBLE);
        startSpeedTicker();
        new Thread(() -> {
            try {
                status("Verifying drive…", 50);
                if (isoKind == IsoKind.WINDOWS) verifyWindows();
                else verifyRaw();
                status("Verify complete ✓", 1000);
            } catch (Exception e) {
                status("❌ Verify failed", -1);
                log("❌ Verify failed: " + e.getMessage());
            } finally {
                working = false;
                runOnUiThread(() -> cancelBtn.setVisibility(View.GONE));
            }
        }).start();
    }

    private void verifyRaw() throws Exception {
        ParcelFileDescriptor[] holder = new ParcelFileDescriptor[1];
        FileChannel ch = openIsoChannel(holder);
        UsbBot bot = new UsbBot(usbManager, usbDevice);
        try {
            bot.open();
            long size = Math.min(ch.size(), 64L * 1024 * 1024); // first 64 MiB sample
            MessageDigest isoMd = MessageDigest.getInstance("SHA-256");
            MessageDigest usbMd = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1024 * 1024];
            long pos = 0;
            while (pos < size) {
                checkCancel();
                int want = (int) Math.min(buf.length, size - pos);
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, want);
                while (bb.hasRemaining()) { int n = ch.read(bb, pos + bb.position()); if (n < 0) break; }
                isoMd.update(buf, 0, want);
                readBytes.addAndGet(want);
                int sectors = (want + 511) / 512;
                bot.readSectors(pos / 512, buf, 0, sectors);
                usbMd.update(buf, 0, want);
                readBytes.addAndGet(want);
                pos += want;
                status("Verifying… " + human(pos) + " / " + human(size),
                        (int) (50 + 940 * pos / Math.max(1, size)));
            }
            boolean ok = MessageDigest.isEqual(isoMd.digest(), usbMd.digest());
            log("Read-back check (first " + human(size) + "): " + (ok ? "MATCH ✓" : "MISMATCH ✗"));
            if (!ok) throw new IOException("Drive contents do not match the image");
        } finally { bot.close(); ch.close(); holder[0].close(); }
    }

    /**
     * Mount the FAT32 partition at a known LBA through libaums' FAT32
     * layer. Works for GPT too (libaums has no GPT parser, so partition
     * discovery would find nothing there).
     */
    private FileSystem openFat32(BlockDevice dev, long partStart, long partSectors)
            throws IOException {
        PartitionTableEntry entry = new PartitionTableEntry(PartitionTypes.FAT32,
                (int) partStart, (int) Math.min(partSectors, Integer.MAX_VALUE));
        Partition part = new Partition(new BotBlockDriver(dev), entry);
        return FileSystemFactory.INSTANCE.createFileSystem(entry, part);
    }

    private void verifyWindows() throws Exception {
        ParcelFileDescriptor[] holder = new ParcelFileDescriptor[1];
        FileChannel ch = openIsoChannel(holder);
        try {
            Iso9660 iso = Iso9660.open(Iso9660.fromFileChannel(ch));
            Iso9660.Entry bootWim = iso.find("sources/boot.wim");
            UsbBot bot = new UsbBot(usbManager, usbDevice);
            bot.open();
            try {
                long partStart = Fat32Formatter.detectPartitionStart(bot);
                if (partStart < 0) throw new IOException("No FAT32 partition found (MBR/GPT)");
                log("FAT32 partition at LBA " + partStart);
                FileSystem fs = openFat32(bot, partStart, bot.sectorCount() - partStart);
                UsbFile root = fs.getRootDirectory();
                boolean boot = exists(root, "efi/boot/bootx64.efi");
                boolean legacy = exists(root, "bootmgr");
                boolean setup = exists(root, "sources/boot.wim")
                        && (exists(root, "sources/install.wim") || exists(root, "sources/install.esd")
                            || exists(root, "sources/install.swm"));
                log("UEFI bootloader (bootx64.efi): " + (boot ? "✓" : "✗ MISSING"));
                log("Legacy bootloader (BOOTMGR): " + (legacy ? "✓" : "✗ MISSING"));
                log("Windows setup image: " + (setup ? "✓" : "✗ MISSING"));
                if ((!boot && !legacy) || !setup) throw new IOException("Boot files missing on drive");
                // read-back: hash first 8 MiB of boot.wim on drive vs ISO
                if (bootWim != null) {
                    UsbFile bw = findFile(root, "sources/boot.wim");
                    long sample = Math.min(bootWim.size, 8L * 1024 * 1024);
                    MessageDigest isoMd = MessageDigest.getInstance("SHA-256");
                    byte[] buf = new byte[1024 * 1024];
                    long pos = 0;
                    while (pos < sample) {
                        int want = (int) Math.min(buf.length, sample - pos);
                        iso.readAt(bootWim, pos, buf, 0, want);
                        isoMd.update(buf, 0, want); readBytes.addAndGet(want);
                        pos += want;
                    }
                    MessageDigest usbMd = MessageDigest.getInstance("SHA-256");
                    pos = 0;
                    while (pos < sample) {
                        checkCancel();
                        int want = (int) Math.min(buf.length, sample - pos);
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, want);
                        bw.read(pos, bb);
                        usbMd.update(buf, 0, want); readBytes.addAndGet(want);
                        pos += want;
                        status("Verifying boot.wim… " + human(pos),
                                (int) (50 + 940 * pos / Math.max(1, sample)));
                    }
                    boolean ok = MessageDigest.isEqual(isoMd.digest(), usbMd.digest());
                    log("boot.wim read-back (" + human(sample) + "): " + (ok ? "MATCH ✓" : "MISMATCH ✗"));
                    if (!ok) throw new IOException("boot.wim on drive does not match the ISO");
                }
            } finally { bot.close(); }
        } finally { ch.close(); holder[0].close(); }
    }

    private UsbFile findFile(UsbFile root, String path) throws IOException {
        UsbFile cur = root;
        for (String part : path.split("/")) {
            UsbFile next = null;
            for (UsbFile f : cur.listFiles()) if (f.getName().equalsIgnoreCase(part)) { next = f; break; }
            if (next == null) throw new IOException(path + " not found on drive");
            cur = next;
        }
        return cur;
    }

    private void makeRaw() throws Exception {
        ParcelFileDescriptor[] holder = new ParcelFileDescriptor[1];
        FileChannel ch = openIsoChannel(holder);
        UsbBot bot = new UsbBot(usbManager, usbDevice);
        try {
            status("Opening drive…", 10);
            bot.open();
            long driveBytes = bot.sectorCount() * 512L;
            long size = ch.size();
            log("Drive: " + human(driveBytes) + " · Image: " + human(size));
            if (size > driveBytes) throw new IOException("Image is larger than the drive!");
            // hybrid check: MBR signature in first sector
            ByteBuffer first = ByteBuffer.allocate(512);
            ch.read(first, 0);
            if ((first.get(510) & 0xFF) != 0x55 || (first.get(511) & 0xFF) != 0xAA)
                log("⚠ No boot signature in image — raw write will proceed, but it may not boot");
            status("Writing raw image…", 20);
            byte[] buf = new byte[1024 * 1024];
            long pos = 0; long lba = 0;
            while (pos < size) {
                checkCancel();
                int want = (int) Math.min(buf.length, size - pos);
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, want);
                while (bb.hasRemaining()) { int n = ch.read(bb, pos + bb.position()); if (n < 0) break; }
                int sectors = (want + 511) / 512;
                if (want % 512 != 0) java.util.Arrays.fill(buf, want, sectors * 512, (byte) 0);
                readBytes.addAndGet(want);
                bot.writeSectors(lba, buf, 0, sectors);
                writeBytes.addAndGet(want);
                pos += want; lba += sectors;
                status("Writing… " + human(pos) + " / " + human(size), (int) (20 + 960 * pos / size));
            }
            bot.sync();
            log("Raw write complete ✓ " + human(size));
        } finally {
            bot.close(); ch.close(); holder[0].close();
        }
    }

    private void makeWindows() throws Exception {
        ParcelFileDescriptor[] holder = new ParcelFileDescriptor[1];
        FileChannel ch = openIsoChannel(holder);
        try {
            Iso9660 iso = Iso9660.open(Iso9660.fromFileChannel(ch));
            List<Iso9660.Entry> files = new ArrayList<>();
            long total = 0;
            for (Iso9660.Entry e : iso.entries()) if (!e.directory) { files.add(e); total += e.size; }
            log(files.size() + " files, total " + human(total));

            // 1) Format FAT32 (raw)
            status("Formatting FAT32…", 30);
            UsbBot bot = new UsbBot(usbManager, usbDevice);
            long driveBytes;
            final Fat32Formatter.Result[] fmt = new Fat32Formatter.Result[1];
            try {
                bot.open();
                driveBytes = bot.sectorCount() * 512L;
                log("Drive: " + human(driveBytes));
                if (total > driveBytes - (256L << 20))
                    throw new IOException("Drive too small! Need at least " + human(total + (256L << 20)));
                fmt[0] = Fat32Formatter.format(bot, "WINDOWS",
                        gptScheme ? Fat32Formatter.SCHEME_GPT : Fat32Formatter.SCHEME_MBR,
                        legacyBoot);
                log("FAT32 format ✓ (" + (gptScheme ? "GPT" : "MBR") + " · "
                        + (legacyBoot ? "Legacy BIOS" : "UEFI") + " · label: WINDOWS)");
            } finally { bot.close(); }
            Thread.sleep(600); // let the drive settle before libaums re-opens it

            // 2) Copy files with libaums FAT32 layer, mounted at the LBA
            // FLUX just formatted (required for GPT: no GPT parser in libaums)
            status("Copying files…", 60);
            UsbBot copyBot = new UsbBot(usbManager, usbDevice);
            copyBot.open();
            try {
                FileSystem fs = openFat32(copyBot, fmt[0].partitionStart, fmt[0].partitionSectors);
                UsbFile root = fs.getRootDirectory();
                log("FAT32 mounted ✓ free " + human(fs.getFreeSpace()));

                long[] copied = {0};
                final long totalBytes = total;
                for (Iso9660.Entry e : files) {
                    checkCancel();
                    String path = e.path;
                    boolean isWim = path.equalsIgnoreCase("sources/install.wim");
                    if (isWim && e.size > FAT32_MAX) {
                        log("install.wim " + human(e.size) + " → splitting into .swm parts…");
                        UsbFile dir = ensureDir(root, "sources");
                        splitWimToUsb(iso, e, dir, copied, totalBytes);
                    } else {
                        if (e.size > FAT32_MAX)
                            throw new IOException(path + " is over 4 GiB and cannot fit on FAT32");
                        copyFile(iso, e, root, fs.getChunkSize());
                        copied[0] += e.size;
                    }
                    status("Copying… " + human(copied[0]) + " / " + human(totalBytes),
                            (int) (60 + 900 * copied[0] / Math.max(1, totalBytes)));
                }

                // 3) Verify key boot files exist
                status("Verifying boot files…", 975);
                UsbFile r2 = fs.getRootDirectory();
                boolean boot = exists(r2, "efi/boot/bootx64.efi");
                boolean legacy = exists(r2, "bootmgr");
                boolean setup = exists(r2, "sources/boot.wim")
                        && (exists(r2, "sources/install.wim") || exists(r2, "sources/install.esd")
                            || exists(r2, "sources/install.swm"));
                log("UEFI bootloader (bootx64.efi): " + (boot ? "✓" : "✗ MISSING"));
                log("Legacy bootloader (BOOTMGR): " + (legacy ? "✓" : "✗ MISSING"));
                log("Windows setup image: " + (setup ? "✓" : "✗ MISSING"));
                if (legacyBoot && !legacy)
                    throw new IOException("Verify fail — BOOTMGR missing (needed for Legacy BIOS)");
                if (!legacyBoot && !boot)
                    throw new IOException("Verify fail — bootx64.efi missing (needed for UEFI)");
                if (!setup) throw new IOException("Verify fail — setup image missing");
                long freeBytes = fs.getFreeSpace();
                copyBot.close();
                // libaums only maintains the first FAT; mirror it to the
                // second FAT and refresh FSInfo so the volume is fully clean.
                status("Syncing FAT…", 990);
                UsbBot bot2 = new UsbBot(usbManager, usbDevice);
                try {
                    bot2.open();
                    Fat32Formatter.Result r = fmt[0];
                    long fat1 = r.partitionStart + 32;
                    long fat2 = fat1 + r.fatSectors;
                    byte[] buf = new byte[512 * 128];
                    long left = r.fatSectors, doneS = 0;
                    while (left > 0) {
                        int n = (int) Math.min(128, left);
                        bot2.readSectors(fat1 + doneS, buf, 0, n);
                        bot2.writeSectors(fat2 + doneS, buf, 0, n);
                        doneS += n; left -= n;
                    }
                    long clusterBytes = (long) r.sectorsPerCluster * 512;
                    long freeClusters = freeBytes / clusterBytes;
                    byte[] fsinfo = new byte[512];
                    bot2.readSectors(r.partitionStart + 1, fsinfo, 0, 1);
                    for (int i = 0; i < 4; i++) fsinfo[488 + i] = (byte) (freeClusters >> (8 * i));
                    bot2.writeSectors(r.partitionStart + 1, fsinfo, 0, 1);
                    bot2.writeSectors(r.partitionStart + 7, fsinfo, 0, 1);
                    // libaums gives BOOTMGR an LFN + mangled short name;
                    // legacy VBR code searches the 8.3 name, so normalise it
                    boolean fixed = Fat32Formatter.fixBootmgrShortName(bot2, r.partitionStart);
                    log("BOOTMGR 8.3 name for legacy boot: " + (fixed ? "✓" : "not found"));
                    if (legacyBoot && !fixed)
                        throw new IOException("Could not set BOOTMGR short name for Legacy BIOS");
                    bot2.sync();
                    log("Second FAT sync ✓");
                } finally { bot2.close(); }
            } catch (Exception e) {
                copyBot.close();
                throw e;
            }
        } finally {
            ch.close(); holder[0].close();
        }
    }

    private boolean exists(UsbFile root, String path) {
        try {
            UsbFile cur = root;
            for (String part : path.split("/")) {
                UsbFile next = null;
                for (UsbFile f : cur.listFiles()) if (f.getName().equalsIgnoreCase(part)) { next = f; break; }
                if (next == null) return false;
                cur = next;
            }
            return true;
        } catch (Exception e) { return false; }
    }

    private UsbFile ensureDir(UsbFile root, String path) throws IOException {
        UsbFile cur = root;
        for (String part : path.split("/")) {
            if (part.isEmpty()) continue;
            UsbFile next = null;
            for (UsbFile f : cur.listFiles()) if (f.getName().equalsIgnoreCase(part)) { next = f; break; }
            if (next == null) next = cur.createDirectory(part);
            cur = next;
        }
        return cur;
    }

    private void copyFile(Iso9660 iso, Iso9660.Entry e, UsbFile root, int chunkSize) throws IOException {
        int slash = e.path.lastIndexOf('/');
        UsbFile dir = slash < 0 ? root : ensureDir(root, e.path.substring(0, slash));
        String name = slash < 0 ? e.path : e.path.substring(slash + 1);
        UsbFile out = dir.createFile(name);
        try {
            out.setLength(e.size);
            final long[] offset = {0};
            final int chunk = Math.max(8192, chunkSize);
            // Accumulate into chunk-sized buffers: libaums writes fastest in
            // whole filesystem chunks.
            final byte[] acc = new byte[chunk];
            final int[] accLen = {0};
            iso.stream(e, (buf, off, len) -> {
                readBytes.addAndGet(len);
                int pos = off, left = len;
                while (left > 0) {
                    int n = Math.min(chunk - accLen[0], left);
                    System.arraycopy(buf, pos, acc, accLen[0], n);
                    accLen[0] += n; pos += n; left -= n;
                    if (accLen[0] == chunk) {
                        out.write(offset[0], ByteBuffer.wrap(acc));
                        writeBytes.addAndGet(chunk);
                        offset[0] += chunk; accLen[0] = 0;
                    }
                }
            });
            if (accLen[0] > 0) { out.write(offset[0], ByteBuffer.wrap(acc, 0, accLen[0])); writeBytes.addAndGet(accLen[0]); }
            out.flush();
        } finally { out.close(); }
    }

    private void splitWimToUsb(Iso9660 iso, final Iso9660.Entry wim, final UsbFile dir,
                               final long[] copied, final long totalBytes) throws IOException {
        WimSplitter.RandomSource src = new WimSplitter.RandomSource() {
            public long size() { return wim.size; }
            public void read(long offset, byte[] buf, int off, int len) throws IOException {
                iso.readAt(wim, offset, buf, off, len);
                readBytes.addAndGet(len);
            }
        };
        final UsbFile[] current = new UsbFile[1];
        final long[] offset = {0};
        int parts = WimSplitter.split(src, SWM_PART, new WimSplitter.PartFactory() {
            public WimSplitter.PartSink openPart(int idx, long partSize) throws IOException {
                String name = idx == 0 ? "install.swm" : "install" + (idx + 1) + ".swm";
                log("  " + name + " (" + human(partSize) + ")");
                UsbFile f = dir.createFile(name);
                f.setLength(partSize);
                current[0] = f; offset[0] = 0;
                return (buf, off, len) -> {
                    // write in <=1 MiB slices
                    int pos = off, left = len;
                    while (left > 0) {
                        int n = Math.min(1024 * 1024, left);
                        ByteBuffer bb = ByteBuffer.wrap(buf, pos, n);
                        current[0].write(offset[0], bb);
                        writeBytes.addAndGet(n);
                        offset[0] += n; pos += n; left -= n;
                    }
                };
            }
            public void closePart(int idx) throws IOException {
                if (current[0] != null) { current[0].flush(); current[0].close(); current[0] = null; }
            }
        }, (done, total) -> {
            status("Splitting install.wim… " + human(done) + " / " + human(total),
                    (int) (60 + 900 * (copied[0] + done) / Math.max(1, totalBytes)));
        });
        copied[0] += wim.size;
        log("install.wim → " + parts + " part (.swm) ✓");
    }
}
