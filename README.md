# cia3dsnds-android (CIA/NDS Decryptor)

A fork of [Hinoaaaaaf212/cia3ds-android](https://github.com/Hinoaaaaaf212/cia3ds-android)
that adds Nintendo DS/DSi support. It uses its own package ID
(`io.github.somecomputerguy.cia3dsnds`), so it installs alongside the original app.

[<img src="https://img.shields.io/badge/Obtainium-Add%20to%20Obtainium-blueviolet?style=for-the-badge&logo=android" alt="Add to Obtainium" height="32">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/SomeComputerGuy/cia3dsnds-android)
[<img src="https://img.shields.io/github/v/release/SomeComputerGuy/cia3dsnds-android?style=for-the-badge&label=Latest%20APK" alt="Latest release" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases/latest)
[<img src="https://img.shields.io/github/downloads/SomeComputerGuy/cia3dsnds-android/total?style=for-the-badge&label=Downloads" alt="Total downloads" height="32">](https://github.com/SomeComputerGuy/cia3dsnds-android/releases)

Decrypts your own Nintendo 3DS, DS/DSi and WiiU dumps on Android, Windows, macOS and
Linux, for use in emulators.

- **3DS** (`.cia`, `.3ds`, `.cci`): saved as a decrypted `.cia`, `.cci` or `.3ds` for
  [Azahar][azahar] and other 3DS emulators.
- **DS/DSi** (`.nds`, `.dsi`, `.srl`, DSiWare `.cia`): saved as a decrypted `.nds` or
  `.dsi`, optionally trimmed, for melonDS, DeSmuME, NooDS, flashcarts and TWiLight Menu++.
- **WiiU** (`.wud`, `.wux`, title folders — encrypted NUS or decrypted installed): saved
  as a `.wua` for Cemu, or convert between `.wux` and `.wud`. In Bundle, put a WiiU base
  game plus its update and DLC into one `.wua`, or unpack a `.wua`. Wii games from the
  WiiU eShop are saved as `.ciso` for Dolphin. Disc and title keys
  are added by you in *Settings > WiiU Decryption Settings* (paste, file or URL); the app
  ships no keys and downloads no game content.
- **Archives**: pick a `.zip`, `.7z`, `.rar`, `.tar` (plain or compressed) or a single
  compressed file (`.gz`, `.bz2`, `.xz`, `.zst`, `.lzma`) and the games inside are
  converted.
- **Batches**: pick several files, or an archive with several games, and they are all
  converted into a folder you choose.
- **Bundle**: put a 3DS game, its update and its DLC into one `.bcci` file, or unpack
  one.

Runs on phones, tablets, Android TV and Android handhelds (D-pad works), and on Windows,
macOS and Linux PCs.

## Install on a PC

Download the file for your system from the [latest release][latest]:

| System | File |
| --- | --- |
| Windows (x64) | `windows-x64.msi`, or `.zip` to run without installing |
| macOS 12 or later | `macos-arm64.dmg` (Apple silicon) or `macos-x64.dmg` (Intel) |
| Linux (x64, arm64) | `.deb`, or `.tar.xz` to run without installing |

The PC builds are not signed. On Windows choose *More info > Run anyway*. On macOS open
the app once, then allow it in *System Settings > Privacy & Security > Open Anyway*.

## Screenshots

| Start | 3DS game |
| :---: | :---: |
| ![Decrypt screen, nothing picked](docs/screenshots/idle-v1.2.0.png) | ![3DS game with .cia/.cci/.3ds output choices](docs/screenshots/3ds-v1.2.0.png) |
| **DS/DSi game** | **Done** |
| ![DS/DSi game with .nds/.dsi choices and the Trim checkbox](docs/screenshots/nds-v1.2.0.png) | ![Finished decrypt](docs/screenshots/done-v1.2.0.png) |
| **Bundle** | |
| ![Bundle tab with a 3DS game picked](docs/screenshots/bundle-v1.2.0.png) | |

## Usage

1. Tap *Choose a file* and pick a game, several games, or an archive.
2. Pick the output format.
3. Tap the bar at the bottom and choose where to save. Tap it again to stop a running job.

Once a file is picked, *Add files* adds more and the trash button clears the list
after you confirm (the log is kept).

Tap the *Bundle* tab at the top (on narrow phones, the *Decrypt | Bundle* switch) to
put a 3DS game, its update and its DLC into one `.bcci` file, or to unpack one.

Some 3DS games need a seed: the app uses its built-in seed list. Android does not let
apps write to the root of Downloads; pick or create a subfolder.

## Build

Android Studio with NDK `30.0.16248370` and CMake `4.1.2`, and JDK 25:

```sh
git clone -b release https://github.com/SomeComputerGuy/cia3dsnds-android.git
cd cia3dsnds-android
./gradlew :app:assembleDebug
```

The first build compiles the vendored native libraries and takes a few minutes per ABI.

For the PC app, build the native engine with CMake and Ninja (clang on Linux and macOS,
MSYS2 UCRT64 on Windows), then run it:

```sh
cmake -S native -B desktop/build/native -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++
cmake --build desktop/build/native --target cia3ds
./gradlew -PdesktopOnly :desktop:run
```

## Legal

Not affiliated with or endorsed by Nintendo. Nintendo 3DS, Nintendo DS, Nintendo DSi and
Wii U are trademarks of Nintendo.

For dumps you made yourself from games you own. The app and this repository do not
include, download or link to any games, BIOS or firmware. Requests for games, ROMs or
download links will be closed without a reply.

## License

GPL-3.0, see [COPYING](COPYING). Code from upstream cia3ds-android stays under the MIT
License ([LICENSE](LICENSE)). Built on `ctrtool` and `makerom` from
[3DSGuy/Project_CTR][ctr], `ndstool`, libarchive, xz, zstd, bzip2 and microtar; attributions in
[NOTICE](NOTICE). Inspired by [Batch CIA 3DS Decryptor Redux][inspiration].

[inspiration]: https://github.com/xxmichibxx/Batch-CIA-3DS-Decryptor-Redux
[ctr]: https://github.com/3DSGuy/Project_CTR
[azahar]: https://github.com/azahar-emu/azahar
[latest]: https://github.com/SomeComputerGuy/cia3dsnds-android/releases/latest
