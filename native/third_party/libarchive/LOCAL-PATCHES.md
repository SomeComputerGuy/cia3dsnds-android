# Local patches to the vendored libarchive tree

This tree is vendored from the libarchive 3.8.11 release archive
(see README.md), reduced to the read path. Files nothing in the
built read path calls are not vendored at all; README.md lists
exactly what is built. The app builds it in
place for Android, so a re-vendor must re-apply every hunk below
or the app loses the memory limit those hunks enforce. Each hunk
is marked with a `/* cia3ds: ... */` comment in the source.

The limit itself comes from `cia3ds_archive_memlimit_bytes()`
(declared in archive_config.h; the app defines it in
native/jni/archive_jni.cpp): RAM/4, capped at 512 MiB on 32-bit
ABIs, computed from the machine when asked. It is the one plain
default -- nothing sets another value.

## 7z: dictionary clamp and refusal (archive_read_support_format_7zip.c)

Upstream starts the LZMA/LZMA2 raw decoder with no memory limit
at all, and 7-Zip allows dictionaries up to 1536 MiB, so a small
hostile .7z could force a multi-gigabyte allocation. Hunks in
`init_decompression()`, plus one in `setup_decode_folder()`:

- After `lzma_properties_decode()`, the decoded `dict_size` is
  clamped to the folder's unpacked size (`zip->
  folder_outbytes_remaining`, already set by both callers before
  `init_decompression()` runs; a decoder never looks back further
  than the output it produced), with a 4096-byte floor. If the
  clamped size still exceeds the app limit, decoding is refused
  with the error text `cia3ds-dict-too-large:<bytes>`, which
  archive_core.cpp maps to the DICT_TOO_LARGE status.
- In the PPMd branch, the declared model size (`msize`) is
  refused with the same error text when it exceeds the limit,
  before `Ppmd7_Alloc()` allocates it.
- In `setup_decode_folder()`, each BCJ2 sub-stream buffer is
  refused with the same error text before its `malloc()` when
  the sub-streams allocated so far plus this one's declared
  unpack size exceed the limit (all three buffers are live at
  once, so the check is cumulative, not per-buffer).
- BCJ2 sub-stream bytes retained in `zip->sub_stream_buff` are
  reserved against the limit for decoders live alongside them
  (`zip->cia3ds_reserved_bytes`, set in
  `setup_decode_folder()` and subtracted in
  `init_decompression()`'s LZMA and PPMd checks): retained
  buffers plus a decoder dictionary otherwise could each reach
  the full limit at once (~2x peak on a crafted BCJ2 archive).

## xz/lzma filter: memlimit (archive_read_support_filter_xz.c)

Upstream defines `LZMA_MEMLIMIT` as UINT64_MAX ("effectively
disable the limiter") for liblzma >= 5. The definition now
expands to the app's limit, so .xz/.lzma streams (and tar.xz)
report LZMA_MEMLIMIT_ERROR past it instead of allocating the
declared dictionary.

## Entry names without iconv or a locale (archive_string.c)

This build has no iconv and the app never calls setlocale (the
"bionic" C library has no usable UTF-8 locale to switch to
either), so converting a name into the process locale fails for
every non-ASCII name and upstream discards it: 7z and RAR4-Unicode
names arrive as UTF-16, tar pax and RAR4 hdrcharset names as
UTF-8, and archive_core reads names back with
`archive_entry_pathname_utf8`. In
`archive_mstring_copy_mbs_len_l()` (non-Windows branch), after the
locale conversion, a UTF-8 form is now also kept whenever the
source charset is UTF-16BE/LE or UTF-8, using libarchive's own
built-in UTF-16/UTF-8-to-UTF-8 converter
(`archive_string_append_unicode` with a flag-adjusted copy of the
conversion object): no iconv, no locale. Keeping that form makes
the copy a success, so the readers do not fall back or warn;
names with invalid sequences are kept too (the U+FFFD replacements
are a usable name), so they report success as well.
Names in other charsets keep upstream behaviour.
`archive_entry_pathname()` (archive_entry.c) also falls back to
the UTF-8 form whenever the locale conversion fails, instead of
only when errno is EILSEQ: the best-effort conversion above
substitutes '?' without necessarily setting EILSEQ, and tar's
header reader uses `archive_entry_pathname()` to decide whether
a pax name is already set -- missing it made the ustar header
overwrite the pax name with the locale-mangled one. The same
UTF-8 fallback is in `archive_entry_symlink()`,
`archive_entry_hardlink()`, `archive_entry_uname()`,
`archive_entry_gname()` and `archive_entry_sourcepath()` (tar's
pax-linkpath check uses the symlink/hardlink getters the same
way), so a pax link target is not overwritten by the ustar
header's locale-mangled linkname either.

One divergence stays: the kept UTF-8 form is built by calling
`archive_string_append_unicode()` directly, which ignores
`SCONV_NORMALIZATION_C`/`SCONV_NORMALIZATION_D` (normalization
lives in the wchar-stage converters that call bypasses). So a
conversion that asked for normalization (for example a tar
hdrcharset of UTF-8-MAC) keeps the input's composed/decomposed
form where an iconv build would normalize it. Names stay usable
and distinct on ext4/f2fs; only byte-for-byte equality with a
normalizing build differs. This build has no iconv and no wchar
locale path to normalize through, so the divergence is accepted
rather than routed around.

## Empty-block bid behind a filter (archive_read_support_format_tar.c)

Upstream's tar bidder claims any all-zero 512-byte block (an
end-of-archive mark) with bid 10, outbidding the raw format's 1.
Behind a compression filter that block is ambiguous: an empty
tar.gz and a compressed raw stream of zeros (a hostile
multi-gigabyte run of zeros) look identical there, and bidding
tar makes the stream read back as an empty archive. In
`archive_read_format_tar_bid()` the null-block bid is now 0 when
a compression filter is present (`archive_filter_count > 1`), so
the raw format behind the filter wins and the caller counts the
stream against its entry-size cap. An unfiltered all-zero block
still bids as tar.
