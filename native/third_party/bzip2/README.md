# bzip2
Decompressor side of bzip2, for the .bz2 filter. Nothing in the
app compresses, so the compressor is not vendored.

Source: https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz
sha256 ab5a03176ee106d3f0fa90e381da478ddae405918153cca248e682cd0c4a2269.
License: the bzip2 licence (see LICENSE).

## Files used

Built as the `bzip2_static` CMake target:
- `bzlib.c`
- `bzlib.h`
- `bzlib_private.h`
- `crctable.c`
- `decompress.c`
- `huffman.c`
- `randtable.c`

Local change: `bzlib.c` is trimmed to the decompressor API. The
compression entry points (`BZ2_bzCompress*`, `BZ2_bzWrite*`,
`BZ2_bzBuffToBuffCompress`, `BZ2_bzwrite` and their helpers) are
removed, marked `/* cia3ds: ... */`, and `compress.c`/`blocksort.c`
are not vendored, so the decompressor links with no compressor
symbols. `bzlib.h` is upstream's header verbatim (it still
declares the compression API).
