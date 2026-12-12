# Local patches to the vendored Project_CTR tree

This tree is vendored (converted from a submodule in 5936da9), not pristine
upstream 3DSGuy/Project_CTR. The app builds it in place for Android, so a
re-vendor must re-apply every hunk below or the app loses the behaviour
listed (commit hashes are this repo's, where each hunk landed).

## Page-cache hygiene behind streaming writes (46f9601, d3c4ba3, df37bd9, 17b4e55, 471d73e, e8abb49)

A multi-gigabyte streaming copy otherwise leaves gigabytes of dirty pages
in the page cache, and Android's lmkd kills other background apps under
the pressure. Every 64 MiB streamed, the destination range is written
back, waited on, and dropped from cache (`SYNC_FILE_RANGE_WRITE |
SYNC_FILE_RANGE_WAIT_AFTER` via the raw syscall -- bionic declares
sync_file_range only from API 26 -- then `POSIX_FADV_DONTNEED`).
32-bit ARM (armeabi-v7a) has no `__NR_sync_file_range`: there the
syscall is `__NR_arm_sync_file_range` (341), which is
sync_file_range2 and takes (fd, flags, offset, length) instead of
(fd, offset, length, flags); all three helpers use it under
`__arm__` so the writeback is not compiled out on v7a. The v7a calls
pass offset and length as 32-bit halves, not 64-bit values: a 64-bit
argument to the variadic `syscall()` is padded to an even register and
pushed on the stack (AAPCS), and bionic's `syscall()` shifts its
arguments down one register, so the kernel would read the padding and
the offset's low half as the offset.
`WAIT_AFTER` is load-bearing: WRITE alone only queues writeback, so the
pages are still dirty at the fadvise and cannot be evicted. Best-effort;
errors are ignored, and the vendored helpers are no-ops off Linux so the
desktop builds keep working (the app copy is Android-only).

There are deliberately three copies of the helper, because the layering
allows no shared one: `native/jni/copy_file.h` (app header, outside this
tree), `ctrtool/src/util.cpp` `dropCacheBehind`, and `makerom/src/utils.c`
`DropCacheBehind` (C, like the rest of makerom). ctrtool and makerom are
separate upstream tools with standalone builds; sharing code between them
or with the app header would break those builds. The copies are not
identical: the app copy is Android-only (no `_WIN32` branch) and drops
both source and destination ranges, ctrtool drops only the destination,
and makerom drops both input and output; the two vendored copies compile
to no-op stubs wherever Linux's `sync_file_range` syscall is unavailable
(`_WIN32`, macOS). Keep them in step by hand. Files: `ctrtool/src/util.{cpp,h}` (including the 64 MiB loop in `writeStreamToStream`, which `NcchProcess.cpp` region extraction calls instead of copying), `makerom/src/
utils.{c,h}` and the 64 MiB loops in `makerom/src/cia.c` and
`makerom/src/ncsd.c`, plus `FileStream::fd()` in
`ctrtool/deps/libtoolchain/include/tc/io/FileStream.h` / `src/io/
FileStream.cpp`, which exposes the underlying descriptor the ctrtool
loops drop behind.

## makerom: version macros clobbered the title version indices (c310256)

`makerom/src/version.h` named its macros `VER_MAJOR`/`VER_MINOR`/
`VER_PATCH`, which are also the `title_ver_index` enum in
`user_settings.h`; as macros they made `user_settings.c` write
`titleVersion[19]` instead of `titleVersion[VER_MINOR]`, silently
dropping the minor part of `-ver`/`-minor`. Renamed to `MAKEROM_VER_*`
with a comment in the header.

## ctrtool: TWL (DSiWare) titles (80607f8, 9b47897)

A TWL CIA holds an SRL instead of NCCH partitions. `CiaProcess.cpp` /
`CiaProcess.h` (`mIsTwlTitle`, `mNcchOutputRequested`): skip the
"TWL title processing not supported" throw when only `--contents`
extraction was requested (already done by then), but still fail callers
that asked for NCCH regions, whose output would otherwise silently
never be written. An explicitly passed `-i`/`--info` also counts as a
region request (`Settings` records `opt.info_explicit`, threaded
through `main.cpp`'s CIA branch), so an info-only request on a TWL
title fails as upstream did, while the default info output -- and the
app's `--contents`-only TWL path -- are unaffected.

## makerom: stream file-backed content instead of loading it (d9487f0, 1e940d7, c1e67ef, 86a57bb, 7f21c691, 177d556, 21d4ebc)

CIA/CCI contents can be large, so makerom streams them from disk
(`cia.c`, `ncsd.c`, the `fileBacked` fields in `cia_build.h` /
`ncsd_build.h`, `cardinfo.c`, `makerom.c`) instead of loading each NCCH
into the heap. 21d4ebc fixes a crash in that streaming path. Streaming
keeps the upstream semantics that matter: secondary CIA contents get
the programId check/rewrite and DLC Optional flag (rewritten headers
are kept in memory in `cia_build.h`'s `header`/`headerModified` and
hashed/streamed from there, inputs never modified), CCI partitions
similarly emit their retitled header from memory at the output offset,
and an encrypted CIA build falls back to the in-memory path in
`makerom.c` (streaming cannot encrypt). An output path aliasing a
content input is refused (`SameFile` in `utils.c`) before the "wb"
open truncates it. The NCCH0 prefix read in `cia.c` covers only the
header, exheader/access descriptor, ExeFS header and icon for
plaintext partitions, and every copy out of it is bounds-checked
against its length.

## makerom: `-content <path>:<index>` parsing (47f2b05)

`makerom/src/user_settings.c` parses the `<path>:<index>` form of
`-content` (a path may itself contain colons on the Windows drive-letter
form that prompted the fix).

## mbedtls: ARMv8 AES dispatch hooks (5936da9)

Both vendored mbedtls copies (`ctrtool/deps/libmbedtls/src/aes.c` and
`makerom/deps/libmbedtls/src/aes.c`) dispatch to the app's ARMv8
hardware-AES backend in `native/aes_armv8.c` (outside this tree) on
arm64. Both copies' `include/mbedtls/aes.h` also gain
`hw_dec_rk[16*15]` / `hw_dec_rk_valid` fields in `mbedtls_aes_context`
under `__aarch64__ && CIA3DS_HW_AES` (a struct-layout change): a
re-vendor that patches only the `.c` files fails to compile on arm64.
`CIA3DS_HW_AES` must therefore stay a global compile definition
(`native/CMakeLists.txt`) so every target agrees on the layout. Only
the ctrtool copy is built; makerom links that same `mbedtls_static`
(makerom's copy is byte-identical and kept unbuilt).
