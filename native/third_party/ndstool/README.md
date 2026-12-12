# ndstool
Sources for manipulating Nintendo DS ROMs, for the NDS/DSi secure-area
decryption and the CRC-16 tables. Maintained by devkitPro; the original
author is Rafael Vuijk (DarkFader).

Source: https://github.com/devkitPro/ndstool at commit
76e8b681bb225d945a48852821e03114e6c7ce1c ("release 2.3.1", 2024-01-08).
License: GPL-3.0 (see COPYING).

## Files used

Only the secure-area decryption and CRC code is built, as the
`ndstool_static` CMake target; the CLI, ROM creation/extraction and
banner code are not used, and neither is the secure-area encryption
direction. Upstream's `DetectRomType` (in its `header.cpp`) is not
vendored either: the core's sniff validates the secure area before
`DecryptSecureArea` is called, so re-deriving the ROM type there
would only repeat that verdict. The two words at 0x4000 keep
upstream's already-decrypted (0) and no-secure-area (-1) outcomes; the
caller never passes the latter.
`DecryptSecureArea` keeps its file and header in locals (the header
zeroed on entry, exactly as the old caller-side reset of the upstream
`header` global did), and the Blowfish state is per-call too, so
concurrent calls share no mutable state and need no lock.

- `source/encryption.cpp`, `source/encryption.h` - secure-area
  Blowfish decryption (with the built-in `encr_data` card hash table)
  and `DecryptSecureArea`.
- `source/crc.cpp`, `source/crc.h` - the CRC-16 table and `CalcCrc16`.
- `source/header.h` - the packed 0x1000-byte cartridge header struct
  (the first part of the 0x4000-byte header area).
- `source/ndstool.h`, `source/types.h`, `source/little.h` - declarations
  the above include.

## Local changes

`encryption.h` and `encryption.cpp` carry small patches, each marked
with a `cia3ds patch` comment:

- The upstream encrypt direction is dropped: `encrypt_arm9`, `init0`,
  the encrypt branch of `EnDecryptSecureArea` (the static-area
  tables, test patterns and CRC recomputation it wrote) and the
  `u64` `encrypt`/`decrypt` overloads (whose only caller was that
  direction) are removed, leaving `DecryptSecureArea`, the decrypt
  branch of upstream's function. `DecryptSecureArea` returns an `int`
  (0 = ok / already decrypted, 1 = verification failed, -1 = IO error
  or no secure area) instead of calling `exit(1)`; its filename
  parameter is `const char *`. The remaining helpers (`encr_data`,
  `lookup`, `encrypt`, `decrypt`, `update_hashtable`, `init1`,
  `init2`, `decrypt_arm9`) are `static` and `decrypt_arm9` is no
  longer declared in `encryption.h`: `DecryptSecureArea` is the one
  entry point this vendoring exports, so the generic names cannot
  collide with future vendored components at static-link time.
  Upstream's `DetectRomType` call is dropped (the core's sniff has
  already validated the secure area, and this is only called for an
  encrypted secure area): the 0x200..0x4000 scan goes with it, and
  the 0x3E00 zero fill is one `fwrite` of a zero buffer instead
  of one `fputc` per byte. The two words at 0x4000 keep upstream's
  already-decrypted (0) and no-secure-area (-1) outcomes; the
  caller never passes the latter. `DecryptSecureArea` checks the
  result of every
  `fread`/`fseek`/`fwrite` on the staged file, plus
  `fflush`/`ferror` before reporting success, so a failed write
  (e.g. ENOSPC) returns -1 instead of silently corrupting the ROM.
- The `printf`/`fprintf` status messages are removed; the caller logs
  through its own callback instead.
- `little.h` includes `<endian.h>` when `BYTE_ORDER` is not defined yet
  (Android bionic's `<sys/param.h>` does not define it); the
  commented-out template block and the unused `unsigned_long`/
  `signed_long` and `signed_int`/`signed_short` wrappers are dropped
  (`header.h` uses only `unsigned_int`/`unsigned_short`).
- `crc.h`: upstream's generic `CalcCcitt`/`CalcCrc`/`FCalcCrc`/
  `RevCrc`/`FixCrc`/`FFixCrc` templates are dropped with their
  CCITT-16/CRC-32 instantiations; `CalcCrc16` is the one CRC-16 of
  upstream's `CalcCrc` template, kept as a plain function over
  `crc16tab` (no GNU `typeof` macro gymnastics).
- `crc.cpp`: the unused CCITT-16 (`ccitt16tab`) and CRC-32
  (`crc32tab`) tables are dropped; only `crc16tab` is built.
- `encryption.cpp`: the Blowfish hash table (`card_hash`) and state
  words (`arg2`) are per-call locals of `decrypt_arm9` (`init1`
  takes them as parameters) instead of upstream's file-scope
  statics, and its now-unused `crc.h` include is dropped.
- `ndstool.h`: the unused upstream CLI/banner/overlay declarations
  are dropped -- the `MAX_FILEMASKS`/`BANNER_*` defines and the
  `header`/`fNDS` globals alike, with the `<sys/stat.h>`,
  `<dirent.h>`, `<fcntl.h>`, `<vector>` and `<utility>` includes
  that only served them, and the `ROMTYPE_*` defines (nothing names
  a ROM type any more).
- `header.h`: the `CalcHeaderCRC`/`CalcLogoCRC`/`CalcSecureAreaCRC`
  declarations are dropped with the encrypt direction (their only
  callers were the encrypt branch), and so are the `Country`/`Maker`
  tables with their `extern`s and the
  `FixHeaderCRC`/`ShowInfo`/`HashAndCompareWithList` declarations
  (no definitions are vendored); `DetectRomType`'s declaration goes
  too, as the helper itself is not vendored.
