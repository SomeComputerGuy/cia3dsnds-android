# libarchive
Read-side archive library for the archive formats beyond zip (7z,
RAR4, RAR5, tar and the compressed-single-file forms). The app
registers only the formats and filters it uses, explicitly, in
native/jni/archive_core.cpp.

Source: https://github.com/libarchive/libarchive release 3.8.11
(2026-10-30); release archive libarchive-3.8.11.tar.xz sha256
a3dc0872b1b39da34dc18ef1b944f0f11ffd37425d70ae04be679279f1cf43d2.
License: BSD-2-Clause overall (see COPYING; the per-file statements
control). Exceptions in this tree: the BLAKE2 files
(`archive_blake2.h`, `archive_blake2_impl.h`, `archive_blake2s_ref.c`,
`archive_blake2sp_ref.c`) are triple-licensed CC0/OpenSSL/Apache-2.0,
the PPMd7 files (`archive_ppmd7.c`, `archive_ppmd7_private.h`,
`archive_ppmd_private.h`) are public domain, the BCJ converters
embedded in `archive_read_support_format_7zip.c` carry public-domain
and 0BSD notices (see that file), and the file-flags converters at
the end of `archive_entry.c` carry a UC Regents BSD notice
(conditions 1, 2 and 4).

## Files used

Only the read path is built, as the `libarchive_static` CMake
target: the core read machinery, the 7zip/rar/rar5/tar/raw format
readers, the gzip/bzip2/xz/zstd filters, the PPMd7 model
(7z and RAR4) and the BLAKE2 reference code (RAR5 checksums).
No write side, no other format readers and no
*_all registration files are vendored. Upstream files nothing
calls (the passphrase/options/open-fd helpers, the version-details
and digest/cryptor/hmac chain, the date parser, the cmdline and
pathmatch helpers, the entry stat/strmode/link-resolver helpers,
PPMd8, the rb tree and xxhash) are not vendored either,
nor are headers only they included.

Built sources (25):
- `archive_acl.c`
- `archive_blake2s_ref.c`
- `archive_blake2sp_ref.c`
- `archive_check_magic.c`
- `archive_crc32.c`
- `archive_entry.c`
- `archive_entry_sparse.c`
- `archive_entry_xattr.c`
- `archive_ppmd7.c`
- `archive_random.c`
- `archive_read.c`
- `archive_read_support_filter_bzip2.c`
- `archive_read_support_filter_gzip.c`
- `archive_read_support_filter_xz.c`
- `archive_read_support_filter_zstd.c`
- `archive_read_support_format_7zip.c`
- `archive_read_support_format_rar.c`
- `archive_read_support_format_rar5.c`
- `archive_read_support_format_raw.c`
- `archive_read_support_format_tar.c`
- `archive_string.c`
- `archive_string_sprintf.c`
- `archive_time.c`
- `archive_util.c`
- `archive_virtual.c`

Headers (20): the `archive_*.h` headers those sources
include, plus `archive_config.h`, this app's platform config
(based on upstream's contrib/android/config/android.h, trimmed:
no iconv/OpenSSL/xattr/ACL, with the decoder libraries linked,
and the declaration of the app's memory-limit function).

`android_lf.h` is this app's empty stand-in for upstream's
contrib/android large-file redirect header: the project defines
_FILE_OFFSET_BITS=64 globally (API 24+), so bionic already
provides the 64-bit file interfaces libarchive needs.

Local changes: see LOCAL-PATCHES.md.
