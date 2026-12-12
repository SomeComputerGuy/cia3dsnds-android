# cia3dsnds-android (CIA/NDS Decryptor)

This is a fork of [Hinoaaaaaf212/cia3ds-android](https://github.com/Hinoaaaaaf212/cia3ds-android)
that adds Nintendo DS/DSi support. Its releases are signed with a different key and use the package ID
`io.github.somecomputerguy.cia3dsnds`, so they install alongside the original app, not over it.

[<img src="https://img.shields.io/badge/Obtainium-Add%20to%20Obtainium-blueviolet?style=for-the-badge&logo=android" alt="Add to Obtainium" height="32">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/SomeComputerGuy/cia3dsnds-android)
[<img src="https://img.shields.io/github/v/release/SomeComputerGuy/cia3dsnds-android?style=for-the-badge&label=Latest%20APK" alt="Latest release" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases/latest)
[<img src="https://img.shields.io/github/downloads/SomeComputerGuy/cia3dsnds-android/total?style=for-the-badge&label=Downloads" alt="Total downloads" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases)

On-device decryption of Nintendo 3DS `.cia`, `.3ds`, and `.cci` files and Nintendo
DS/DSi `.nds`, `.dsi`, and `.srl` files. Inspired by the
Windows-only [Batch CIA 3DS Decryptor Redux][inspiration], but a separate
implementation: cia3ds-android wraps the same upstream `ctrtool` and `makerom`
([3DSGuy/Project_CTR][ctr]) in a native Android library, with its own Kotlin
UI and an open-source replacement for the closed `decrypt.exe` the Windows
tool depended on. NDS/DSi secure-area crypto uses the vendored `ndstool`
sources (see License); DSi modcrypt is this app's own code.

Targets phones, tablets, Android TV, and ARM-handheld devices like the
Retroid Pocket and Odin. Output is a fully-decrypted `.cia` (or `.cci`/`.3ds` for
games) that installs in any 3DS emulator that accepts plaintext content
(Citra, Lime3DS, [Azahar][azahar]). For NDS/DSi files the output is decrypted,
saved as `.nds` or `.dsi` (your choice in the app, `.nds` by default),
for emulators (melonDS, DeSmuME, NooDS), flashcarts, and TWiLight
Menu++. When a DSi game is decrypted, its "modcrypted" header flag is
cleared and the header checksum fixed, so emulators that key off that
flag do not scramble the decrypted areas again. Decrypted DSi images
keep the original RSA signature, so they are emulator/editing images,
not for signature-checking hardware paths.

## Screenshots

| Start | 3DS game |
| :---: | :---: |
| ![Decrypt screen, nothing picked](docs/screenshots/idle-v1.1.0.png) | ![3DS game with .cia/.cci/.3ds output choices](docs/screenshots/3ds-v1.1.0.png) |
| **DS/DSi game** | **Done** |
| ![DS/DSi game with .nds/.dsi choices and the Trim checkbox](docs/screenshots/nds-v1.1.0.png) | ![Finished decrypt, Done in the bottom bar](docs/screenshots/done-v1.1.0.png) |

## Status

Version 1.1.0. Stable and feature-complete. The full pipeline (ctrtool
extract, NCCH-flags patch, makerom rebuild) works for `.cia`, `.3ds`, and
`.cci` input across game, DLC, update, and system titles. DSiWare `.cia`
files and `.nds`/`.dsi`/`.srl` input go through the DS/DSi path and come
out as decrypted `.nds` or `.dsi`. An archive holding one or more of
those files (`.zip`, `.7z`, `.rar`, a `.tar` or compressed tar, or a
single compressed file) can be picked instead; see Usage below. New
features land occasionally; see the
[releases](https://github.com/SomeComputerGuy/cia3dsnds-android/releases) for what's
changed.

## Build

Requirements:

- Android Studio Ladybug Feature Drop (2024.2.2) or newer with NDK `28.2.13676358` and
  CMake `4.1.2` installed via the SDK manager
- JDK 17

```sh
git clone -b release https://github.com/SomeComputerGuy/cia3dsnds-android.git
cd cia3dsnds-android
./gradlew :app:assembleDebug
```

The first build pulls and compiles `ctrtool`, `makerom`, mbedTLS, libfmt,
libyaml, libblz, libtoolchain, libnintendo-n3ds, and libbroadon-es from
vendored sources under `native/third_party/Project_CTR/`, plus ndstool from
`native/third_party/ndstool/` and the archive decoders libarchive, liblzma,
zstd, and bzip2 from `native/third_party/`. Expect 5–10
minutes on first build per ABI; subsequent builds are incremental.

The output APK is at `app/build/outputs/apk/debug/app-debug.apk`. Sideload
with `adb install` or transfer to the device manually.

## Usage

The **Decrypt** screen handles one file or many. **Settings**, **Log**
(writing or copying the job log) and **About** open from the icons at
the top right; on a narrow phone they are all in the ⋮ menu there.
**Settings** holds the appearance (System/Light/Dark) and the output
filename template (`{name}` and `{format}`; default `{name}-decrypted`).
When nothing is picked yet, a one-line hint under *Choose a file* says
what can be picked, and the ? next to it opens the *Accepted Formats:*
list. Pick messages (a refused file, an archive problem) show at the
bottom of the left panel. The log stays pinned to its newest line
while a job runs; scroll up and it stays where you left it.

### Single file

1. Tap *Choose a file* and pick the file (or an archive, see below).
   Opening a supported file from another app lands on the same screen.
   A file that is not a supported game or archive is refused at the
   bottom of the left panel ("That isn't a supported game or
   archive.").
2. Pick the output format. For 3DS files: `.cia`, `.cci`, or `.3ds` (the
   latter two only apply to game titles; other titles fall back to
   `.cia` automatically with a warning). For NDS/DSi files: pick
   `.nds` or `.dsi` (the extension is your choice, `.nds` by default;
   the two are the same file with a different extension) and tick
   *Trim* to cut the output down to the used size (saved untrimmed,
   with a warning, if the header's used size is not usable). The
   output is decrypted.
   - An already-decrypted file is not decrypted again. Picking the
     type it already is skips it ("Already decrypted, nothing to
     do."), unless a trimmed output was picked and trimming is
     possible; picking another type converts it (for example `.3ds`
     to `.cia`, or `.nds` to `.dsi`).
   - A DS-mode dump of a DSi-enhanced game (the DSi part is not in
     the file) is processed as an NDS game; the log notes the missing
     DSi area. There is no DSi area in it to decrypt.
3. Tap *Decrypt and save* (*Trim and save* for a trimmed NDS/DSi
   output) in the bar at the bottom of the screen, choose a
   destination filename, and watch that bar fill while the job runs.
   While it runs the bar says *Tap to stop*; tapping it asks you to
   confirm, and the bar then shows *Stopping…* until the job has
   really stopped.

Some 3DS titles need a per-title seed to decrypt. The app uses its
bundled seed list first; only a title that is not in it is looked up
online, and only while you are online. The log says where the seed
came from, and if the lookup server cannot be reached the app stops
trying for a few minutes instead of waiting on every file.

### Multiple files

#### Several loose files

1. Tap *Choose a file* and pick several
   `.cia`/`.3ds`/`.cci`/`.nds`/`.dsi`/`.srl` files at once, or pick
   one file and add more afterwards (below). Picking one file
   first uses the single-file flow above.
   - After the first pick, the *Add files* button at the bottom of
     the left panel adds more files to the list; used after a
     single-file pick it grows that pick into several loose files.
     A file already in the list is not added again (the log says
     *Already in the list: ...*). The button is not offered for an
     archive input, and an archive picked through it (a `.zip`,
     `.7z`, `.rar`, a `.tar` or compressed tar, or a single
     compressed file) is listed as skipped, not expanded.
   - After a run where at least one file succeeded, the button
     becomes *Clear all* instead; it empties the list, succeeded
     and failed files alike. This includes a run that was stopped
     after some files succeeded.
   - A pick can mix 3DS and NDS/DSi files: each file is handled with
     its own family's selected output format, and both selectors are
     shown when the pick holds both.
   - Each file has its own tile (3DS games first, then NDS/DSi
     games); remove a file with its tile's X. Removing files down
     to one (with nothing skipped) returns to the single-file screen.
   - A file that is not a supported game or archive gets a tile with
     a red X ("Not a supported game or archive"); a file whose type
     could not be identified yet also shows the red X. An archive
     picked among several is listed as skipped (with its archive
     icon) instead; pick an archive on its own to convert the files
     inside it.
2. Pick the output format, as for a single file.
3. Tap *Decrypt all* (*Trim all*, or *Process all* for a mixed pick,
   when NDS/DSi trimming is on) in the bar at the bottom of the
   screen and pick an output folder. Outputs go directly into the
   folder you pick; there is no *No folder*/*Grouped* choice for
   loose files (that choice is for an archive, below). If two files would
   get the same output name, later ones get ` (2)`, ` (3)`, ... The log
   has a section per file and ends with a *Done: n ok / n skipped /
   n failed* summary giving the reason each file failed.

#### An archive file

1. Tap *Choose a file* and pick an archive containing one or more
   `.cia`/`.3ds`/`.cci`/`.nds`/`.dsi`/`.srl` files. Supported archives
   are `.zip`, `.7z`, `.rar`, a `.tar` (also compressed, like `.tar.gz`
   or `.tgz`), and a single compressed file (`.gz`, `.bz2`, `.xz`,
   `.zst`, or `.lzma`, e.g. a compressed ROM). Encrypted
   (password-protected) and multi-part archives are not supported;
   extract or join them first, as the message at the bottom of the
   left panel says. An archive that needs too much memory to unpack
   (its compression dictionary is too large for this device) is
   refused the same way; re-pack it with a smaller dictionary.
   - The archive's tile shows an icon for the archive type. Files
     inside that are not games are skipped and named in the log; on
     the archive tile they are also counted beside the files inside.
   - If the archive holds one game inside (other files may be
     skipped), it acts like a single file (save-as); a single-game
     DS/DSi archive's tile shows the game's icon with a small
     archive badge.
   - If it has multiple games, the app switches to batch mode.
   - An archive can mix 3DS and NDS/DSi entries: each entry is handled with its
     own family's selected output format, and both selectors are shown when
     an archive holds both.
2. Pick the output format and the output structure:
   - *No folder*: outputs go directly into the folder you pick.
   - *Grouped*: outputs go into a new subfolder named after the archive.
3. Tap *Decrypt all* (*Trim all*, or *Process all* for a mixed archive,
   when NDS/DSi trimming is on) in the bar at the bottom of the
   screen and pick an output folder. If two entries would get the
   same output name, later ones get ` (2)`, ` (3)`, ...

Jobs run in a foreground service so they survive backgrounding. In a
batch, each output file is created only when that file's turn comes
and, where the storage allows renaming, is written under a temporary
`.part` name until it is finished and renamed into place; a `.part`
file left behind (for example after the app is force-stopped) is an
unfinished output, not a finished decrypt. Archive
entries are extracted lazily, one at a time, so cache pressure stays low
even for large archives — with one exception: an archive picked from a
place that can only hand it over as a stream (for example a cloud
provider) can be read as a stream but cannot be seeked, so a `.7z` is
first copied whole into the cache and kept there for the pick, and needs
room for the whole archive on top of the entry being extracted. A `.7z`
that does not fit is refused; a zip, tar or single compressed file is
copied only when there is plenty of room (twice its size), and is
otherwise read as a stream.

### Picking from Downloads

Android 11+ will not let an app write to the root of Downloads, so when a
batch asks for an output folder, pick (or create) a subfolder of Downloads.

### Android TV / handhelds

Shows up on the Android TV home screen and works with a D-pad. The file
pickers are the standard Android ones, so a connected mouse or gamepad makes
them easier to navigate with a TV remote.

## Legal

This project is not affiliated with, endorsed by, or sponsored by Nintendo.
Nintendo 3DS, Nintendo DS, Nintendo DSi and related names are trademarks of
Nintendo, used here only to describe the file formats the app reads.

CIA/NDS Decryptor is meant for decrypting dumps you made yourself from games
and consoles you own, so you can play your own backups in an emulator or keep
a personal archive. The app and this repository do not include, download, or
link to any games, BIOS, or firmware. Only use it with files you have the
right to use.

Requests for games, ROMs, or download links will be closed without a reply.

## License

The combined app is distributed under GPL-3.0, see [COPYING](COPYING):
the vendored ndstool code is GPL-3.0 and the vendored libblz code is
GPL-3.0-or-later. Upstream cia3ds-android's original code remains under
the MIT License, see [LICENSE](LICENSE). This fork's additions (the
NDS/DSi code, the archive reading code, the Bundle code and any other
code new in this fork) are under GPL-3.0. Archive reading uses the
vendored libarchive, liblzma (xz), zstd and bzip2 libraries
(BSD-2-Clause, 0BSD, BSD-3-Clause and the bzip2 licence respectively).
The archive tile icons are file-icon-vectors' vivid set (MIT).
Third-party attributions in [NOTICE](NOTICE).

[inspiration]: https://github.com/xxmichibxx/Batch-CIA-3DS-Decryptor-Redux
[ctr]: https://github.com/3DSGuy/Project_CTR
[azahar]: https://github.com/azahar-emu/azahar
