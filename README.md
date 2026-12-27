# FLUX ⚡ Boot Beyond Limits.

Create bootable USB drives directly from your Android device.
Designed & Developed by Srijon Ghosh. An Orbit Archives Product.
Version 1.0.0 · © 2026 Orbit Archives. All rights reserved.

Flux is a minimal, powerful USB flashing utility. Turn your Android device
into a portable bootable USB creator with an intuitive interface and
advanced controls. No root. Completely offline. Ad-free.

## Screenshots

<p align="center">
  <img src="preview/flux-home.png" alt="FLUX home screen" width="320">
  <img src="preview/flux-flashing.png" alt="FLUX flashing screen" width="320">
</p>

## Features
- Windows ISO → FAT32 format + file copy + install.wim split into spanned
  .swm parts over the 4 GiB FAT32 limit, signed UEFI bootloader kept,
  boot files verified, second FAT synced.
- Boot Configuration: UEFI / Legacy BIOS × MBR / GPT, all selectable.
  UEFI+GPT, UEFI+MBR (dual-boots legacy too) and Legacy+MBR work;
  Legacy+GPT is blocked with an explanation (legacy BIOS generally
  cannot boot Windows from GPT) and auto-switches the other setting.
- GPT: protective MBR + GPT header/entries + backup header/entries,
  correct CRC32s, Microsoft Basic Data type GUID, single FAT32 partition.
  libaums has no GPT parser, so FLUX mounts its FAT32 layer at the LBA
  it formatted (BotBlockDriver) for copy and Verify Drive.
- Legacy BIOS: original FLUX boot code (boot/flux-mbr.S, boot/flux-vbr.S;
  no Microsoft bytes). MBR code loads the active partition's boot sector;
  FAT32 VBR code finds BOOTMGR and loads it to 2000:0000. After copying,
  BOOTMGR's directory entry is normalised to the 8.3 name the VBR
  searches for (libaums otherwise leaves an LFN + mangled short name).
- Linux hybrid ISO → raw sector-by-sector write.
- Smart USB detection (mass-storage scan + permission flow).
- Real-time progress with live READ / WRITE speed (MB/s) and ETA.
- ISO integrity: SHA-256 of the selected image (Advanced mode).
- Verify Drive: read-back check (Windows: boot files + boot.wim sample
  hash; Raw: first 64 MiB hash) against the selected image.
- Simple & Advanced modes. Liquid Glass dark UI, English.

## Honest limits / untested
- Real OTG pendrive write on a phone and actual PC boot (UEFI and
  legacy) are untested (no hardware in the build environment) — first
  real test is on device. Desktop-verified: GPT structure/CRCs/GUIDs,
  fsck.fat clean, mtools + libaums copy/read-back on GPT and MBR images,
  and the full legacy MBR→VBR→BOOTMGR chain emulated in Unicorn with a
  fake 60 KB BOOTMGR (tail marker checked). QEMU/sgdisk were not
  available in the build environment.
- install.esd over 4 GiB cannot be split; app errors honestly.

## Build
Manual: aapt2 + javac + d8 + zipalign + apksigner (`build.sh`),
JDK 17 + Android SDK 35 in `~/workspace/tools`. minSdk 26 (Android 8.0),
targetSdk 34, debug-signed. Output: `Flux.apk`.

## Download
Free for everyone. Grab `Flux.apk` from the Releases page (Android 8.0+),
install it (allow install from unknown sources), connect a USB drive via OTG,
pick your ISO and flash. No root, no ads, fully offline.

## License
MIT — see [LICENSE](LICENSE). Free to use, modify and share.
Designed & Developed by Srijon Ghosh · An Orbit Archives Product.
