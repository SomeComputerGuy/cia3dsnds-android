cmake_minimum_required(VERSION 3.22)
project(cia3ds C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT ANDROID)
    message(FATAL_ERROR "This CMakeLists is only intended for Android NDK builds.")
endif()

# Silence warnings in vendored third-party code so build logs stay readable.
# Applied PRIVATE to the vendored targets below only; our own targets
# (cia3ds, cia3ds_hw_aes_static) build with the compiler's normal warnings.
set(CIA3DS_VENDORED_WARNINGS
    -Wno-deprecated-declarations
    -Wno-format
    -Wno-unused-parameter
    -Wno-unused-variable
    -Wno-unused-function
    -Wno-sign-compare
    -Wno-implicit-function-declaration
    -Wno-incompatible-pointer-types
    -Wno-int-conversion
    -Wno-pointer-sign
    -Wno-shift-op-parentheses
    -Wno-empty-body
    -Wno-pointer-bool-conversion
    -Wno-tautological-constant-out-of-range-compare
)

add_compile_options(
    $<$<CONFIG:Release>:-O3>
    $<$<CONFIG:Release>:-fvisibility=hidden>
    $<$<CONFIG:Release>:-fvisibility-inlines-hidden>
    $<$<CONFIG:Release>:-ffunction-sections>
    $<$<CONFIG:Release>:-fdata-sections>
)
set(CMAKE_INTERPROCEDURAL_OPTIMIZATION_RELEASE TRUE)

# CIA3DS_HW_AES must be a global definition: the vendored mbedtls aes.h
# changes mbedtls_aes_context layout under it, so every target must agree.
add_compile_definitions(CIA3DS_HW_AES=1)
# 64-bit off_t on armeabi-v7a too: without this bionic's off_t is 32-bit and
# every explicit file offset past 2 GiB truncates (lseek/pread/fseeko in our
# code and in the vendored ctrtool/makerom). Inert on 64-bit ABIs, and the
# *64 symbols it selects were introduced in API 24, our minSdk.
add_compile_definitions(_FILE_OFFSET_BITS=64)

add_library(cia3ds_hw_aes_static STATIC ${CMAKE_CURRENT_SOURCE_DIR}/aes_armv8.c)
target_include_directories(cia3ds_hw_aes_static PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})

set(CTR_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/Project_CTR)
set(CTRTOOL_ROOT ${CTR_ROOT}/ctrtool)
set(MAKEROM_ROOT ${CTR_ROOT}/makerom)

#-----------------------------------------------------------------------------
# Vendored mbedTLS 2.x (the 3DSGuy fork shipped under ctrtool/deps/libmbedtls).
# The single copy used by both ctrtool (via libtoolchain) and makerom
# (makerom_static links mbedtls_static): makerom's own byte-identical copy
# under makerom/deps/libmbedtls is not built -- compiling it too would put
# duplicate mbedtls symbols in the .so, resolved only by archive order.
#-----------------------------------------------------------------------------
set(MBEDTLS_ROOT ${CTRTOOL_ROOT}/deps/libmbedtls)
file(GLOB MBEDTLS_SOURCES "${MBEDTLS_ROOT}/src/*.c")
add_library(mbedtls_static STATIC ${MBEDTLS_SOURCES})
target_compile_options(mbedtls_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(mbedtls_static PUBLIC ${MBEDTLS_ROOT}/include)
target_include_directories(mbedtls_static PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(mbedtls_static PUBLIC cia3ds_hw_aes_static)

#-----------------------------------------------------------------------------
# libfmt (header + 2 .cc).
#-----------------------------------------------------------------------------
set(FMT_ROOT ${CTRTOOL_ROOT}/deps/libfmt)
add_library(fmt_static STATIC
    ${FMT_ROOT}/src/format.cc
    ${FMT_ROOT}/src/os.cc
)
target_include_directories(fmt_static PUBLIC ${FMT_ROOT}/include)
target_compile_options(fmt_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# libtoolchain (ByteData, file streams, crypto wrappers, OptionParser, etc.).
#-----------------------------------------------------------------------------
set(TC_ROOT ${CTRTOOL_ROOT}/deps/libtoolchain)
file(GLOB_RECURSE TC_SOURCES "${TC_ROOT}/src/*.cpp")
add_library(toolchain_static STATIC ${TC_SOURCES})
target_compile_options(toolchain_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(toolchain_static PUBLIC
    ${TC_ROOT}/include
    ${FMT_ROOT}/include
    ${MBEDTLS_ROOT}/include
)
target_link_libraries(toolchain_static PUBLIC fmt_static mbedtls_static)

#-----------------------------------------------------------------------------
# libbroadon-es (placeholder Dummy.cpp; needed to satisfy ctrtool's include).
#-----------------------------------------------------------------------------
set(BES_ROOT ${CTRTOOL_ROOT}/deps/libbroadon-es)
add_library(broadon_es_static STATIC ${BES_ROOT}/src/Dummy.cpp)
target_compile_options(broadon_es_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(broadon_es_static PUBLIC ${BES_ROOT}/include)
target_link_libraries(broadon_es_static PUBLIC toolchain_static)

#-----------------------------------------------------------------------------
# libnintendo-n3ds (CIA/NCCH/RomFs snapshot generators consumed by ctrtool).
#-----------------------------------------------------------------------------
set(N3DS_ROOT ${CTRTOOL_ROOT}/deps/libnintendo-n3ds)
file(GLOB_RECURSE N3DS_SOURCES "${N3DS_ROOT}/src/*.cpp")
add_library(nintendo_n3ds_static STATIC ${N3DS_SOURCES})
target_compile_options(nintendo_n3ds_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(nintendo_n3ds_static PUBLIC
    ${N3DS_ROOT}/include
    ${TC_ROOT}/include
    ${BES_ROOT}/include
)
target_link_libraries(nintendo_n3ds_static PUBLIC toolchain_static broadon_es_static)

#-----------------------------------------------------------------------------
# ctrtool itself, built as a static lib. We rename main() so the binary is
# callable as a function from the JNI layer.
#-----------------------------------------------------------------------------
file(GLOB CTRTOOL_SOURCES
    "${CTRTOOL_ROOT}/src/*.cpp"
    "${CTRTOOL_ROOT}/src/*.c"
)
list(REMOVE_ITEM CTRTOOL_SOURCES "${CTRTOOL_ROOT}/src/main.cpp")
add_library(ctrtool_static STATIC
    ${CTRTOOL_SOURCES}
    ${CTRTOOL_ROOT}/src/main.cpp
)
target_include_directories(ctrtool_static PUBLIC
    ${CTRTOOL_ROOT}/src
    ${TC_ROOT}/include
    ${N3DS_ROOT}/include
    ${BES_ROOT}/include
    ${FMT_ROOT}/include
)
target_link_libraries(ctrtool_static PUBLIC
    nintendo_n3ds_static
    broadon_es_static
    toolchain_static
)
# Rename main() -> ctrtool_main() at compile time so we can call it in-process.
target_compile_definitions(ctrtool_static PRIVATE main=ctrtool_main)
target_compile_options(ctrtool_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# makerom: libblz, libyaml, plus its src/. Built into a static lib with
# renamed main(). It links the single mbedtls_static above.
#
# iconv: makerom's oschar.c includes the NDK <iconv.h> and calls iconv(),
# but bionic has no libiconv. Nobody includes patch/iconv_shim.h for
# makerom; the shim works by link-time symbols -- patch/iconv_shim.c in
# the cia3ds target below provides iconv_open/iconv/iconv_close. The shim
# accepts only UTF-8<->UTF-8 pairs (a byte-copy passthrough) and fails
# closed on every other pair, returning (iconv_t)-1/EINVAL. The only
# iconv conversions are oschar.c's UTF-16 helpers, reached only from
# makerom's RomFS directory code (romfs_fs.c), which our -i partition
# rebuild never calls, so no live path converts.
#-----------------------------------------------------------------------------
set(BLZ_ROOT ${MAKEROM_ROOT}/deps/libblz)
file(GLOB BLZ_SOURCES "${BLZ_ROOT}/src/*.c")
add_library(blz_static STATIC ${BLZ_SOURCES})
target_compile_options(blz_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(blz_static PUBLIC ${BLZ_ROOT}/include)

set(YAML_ROOT ${MAKEROM_ROOT}/deps/libyaml)
file(GLOB YAML_SOURCES "${YAML_ROOT}/src/*.c")
add_library(yaml_static STATIC ${YAML_SOURCES})
target_compile_options(yaml_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_include_directories(yaml_static PUBLIC ${YAML_ROOT}/include)
target_compile_definitions(yaml_static PRIVATE
    HAVE_CONFIG_H=0
)

# Build makerom proper.
file(GLOB MAKEROM_SOURCES "${MAKEROM_ROOT}/src/*.c")
list(REMOVE_ITEM MAKEROM_SOURCES "${MAKEROM_ROOT}/src/makerom.c")
add_library(makerom_static STATIC
    ${MAKEROM_SOURCES}
    ${MAKEROM_ROOT}/src/makerom.c
)
target_include_directories(makerom_static PUBLIC
    ${MAKEROM_ROOT}/src
    ${MBEDTLS_ROOT}/include
    ${BLZ_ROOT}/include
    ${YAML_ROOT}/include
)
target_link_libraries(makerom_static PUBLIC
    mbedtls_static
    blz_static
    yaml_static
)
target_compile_definitions(makerom_static PRIVATE
    main=makerom_main
)
target_compile_options(makerom_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

#-----------------------------------------------------------------------------
# ndstool: vendored devkitPro sources reduced to the secure-area Blowfish
# decryption and CRC-16 (see third_party/ndstool/README.md). Built as a
# static lib like the other vendored components; DecryptSecureArea keeps
# its file/header/Blowfish state in per-call locals, so it needs no glue
# globals from the app side.
#-----------------------------------------------------------------------------
set(NDSTOOL_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/ndstool)
add_library(ndstool_static STATIC
    ${NDSTOOL_ROOT}/source/encryption.cpp
    ${NDSTOOL_ROOT}/source/crc.cpp
)
target_include_directories(ndstool_static PUBLIC ${NDSTOOL_ROOT}/source)
target_compile_options(ndstool_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})


#-----------------------------------------------------------------------------
# zstd (facebook/zstd v1.5.7, BSD-3-Clause; see NOTICE) and ZArchive
# (Exzap/ZArchive, MIT-0; see NOTICE), vendored unmodified under
# third_party/. The Android library builds the ZArchive writer
# (the WUA export path), the reader (Bundle .wua inputs and the
# unpack list; the engine reaches it through an fd stream, never
# OpenFromFile), plus sha_256. The standalone tool's main() is not
# built. zstd likewise builds only common +
# compress: the writer only compresses (ZSTD_compress), so the
# dictBuilder sources would be compiled on every ABI build solely
# for the linker to discard them. The decompress sources are built
# too: libarchive's .zst filter reads through the same library.
#-----------------------------------------------------------------------------
set(ZSTD_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/zstd/lib)
file(GLOB ZSTD_SOURCES
    "${ZSTD_ROOT}/common/*.c"
    "${ZSTD_ROOT}/compress/*.c"
    "${ZSTD_ROOT}/decompress/*.c"
)
add_library(zstd_static STATIC ${ZSTD_SOURCES})
target_include_directories(zstd_static PUBLIC
    ${ZSTD_ROOT}
    ${ZSTD_ROOT}/common
    ${ZSTD_ROOT}/compress
    ${ZSTD_ROOT}/decompress
    ${ZSTD_ROOT}/dictBuilder
)
target_compile_options(zstd_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
# The x86_64 BMI2 assembly fast loop is not built; the C loop is.
target_compile_definitions(zstd_static PRIVATE
    ZSTD_DISABLE_ASM=1
    ZSTD_LEGACY_SUPPORT=0
)

set(ZARCHIVE_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/zarchive)
add_library(zarchive_static STATIC
    ${ZARCHIVE_ROOT}/src/zarchivewriter.cpp
    ${ZARCHIVE_ROOT}/src/zarchivereader.cpp
    ${ZARCHIVE_ROOT}/src/sha_256.c
)
target_include_directories(zarchive_static PUBLIC ${ZARCHIVE_ROOT}/include)
target_compile_options(zarchive_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_link_libraries(zarchive_static PUBLIC zstd_static)

#-----------------------------------------------------------------------------
# Archive reading: vendored libarchive (read side only: 7zip/rar/rar5/tar/raw
# formats and gzip/bzip2/xz/lzma/zstd filters, registered explicitly in
# archive_core.cpp) plus decoder-only liblzma and bzip2 and the zstd library above. See the
# README.md in each third_party directory for sources and licences.
#-----------------------------------------------------------------------------
set(LIBLZMA_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/liblzma)
add_library(lzma_static STATIC
    ${LIBLZMA_ROOT}/common/common.c
    ${LIBLZMA_ROOT}/common/block_util.c
    ${LIBLZMA_ROOT}/common/filter_common.c
    ${LIBLZMA_ROOT}/common/index.c
    ${LIBLZMA_ROOT}/common/stream_flags_common.c
    ${LIBLZMA_ROOT}/common/vli_size.c
    ${LIBLZMA_ROOT}/common/alone_decoder.c
    ${LIBLZMA_ROOT}/common/block_decoder.c
    ${LIBLZMA_ROOT}/common/block_header_decoder.c
    ${LIBLZMA_ROOT}/common/filter_decoder.c
    ${LIBLZMA_ROOT}/common/filter_flags_decoder.c
    ${LIBLZMA_ROOT}/common/index_hash.c
    ${LIBLZMA_ROOT}/common/stream_decoder.c
    ${LIBLZMA_ROOT}/common/stream_flags_decoder.c
    ${LIBLZMA_ROOT}/common/vli_decoder.c
    ${LIBLZMA_ROOT}/check/check.c
    ${LIBLZMA_ROOT}/check/crc32_fast.c
    ${LIBLZMA_ROOT}/check/crc64_fast.c
    ${LIBLZMA_ROOT}/check/sha256.c
    ${LIBLZMA_ROOT}/lz/lz_decoder.c
    ${LIBLZMA_ROOT}/lzma/lzma_decoder.c
    ${LIBLZMA_ROOT}/lzma/lzma2_decoder.c
    ${LIBLZMA_ROOT}/delta/delta_common.c
    ${LIBLZMA_ROOT}/delta/delta_decoder.c
    ${LIBLZMA_ROOT}/simple/simple_coder.c
    ${LIBLZMA_ROOT}/simple/simple_decoder.c
    ${LIBLZMA_ROOT}/simple/x86.c
    ${LIBLZMA_ROOT}/simple/powerpc.c
    ${LIBLZMA_ROOT}/simple/ia64.c
    ${LIBLZMA_ROOT}/simple/arm.c
    ${LIBLZMA_ROOT}/simple/armthumb.c
    ${LIBLZMA_ROOT}/simple/arm64.c
    ${LIBLZMA_ROOT}/simple/sparc.c
    ${LIBLZMA_ROOT}/simple/riscv.c
)
target_include_directories(lzma_static PUBLIC
    ${LIBLZMA_ROOT}/api
    ${LIBLZMA_ROOT}/common
    ${LIBLZMA_ROOT}/check
    ${LIBLZMA_ROOT}/lz
    ${LIBLZMA_ROOT}/lzma
    ${LIBLZMA_ROOT}/rangecoder
    ${LIBLZMA_ROOT}/delta
    ${LIBLZMA_ROOT}/simple
    ${LIBLZMA_ROOT}/tuklib
)
target_compile_definitions(lzma_static PRIVATE
    HAVE_CHECK_CRC32=1
    HAVE_CHECK_CRC64=1
    HAVE_CHECK_SHA256=1
    HAVE_STDINT_H=1
    HAVE_STDBOOL_H=1
    HAVE_INTTYPES_H=1
    HAVE_DECODER_LZMA1=1
    HAVE_DECODER_LZMA2=1
    HAVE_DECODER_X86=1
    HAVE_DECODER_POWERPC=1
    HAVE_DECODER_IA64=1
    HAVE_DECODER_ARM=1
    HAVE_DECODER_ARMTHUMB=1
    HAVE_DECODER_ARM64=1
    HAVE_DECODER_SPARC=1
    HAVE_DECODER_RISCV=1
    HAVE_DECODER_DELTA=1
    TUKLIB_SYMBOL_PREFIX=lzma_
)
target_compile_options(lzma_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

set(BZIP2_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/bzip2)
add_library(bzip2_static STATIC
    ${BZIP2_ROOT}/bzlib.c
    ${BZIP2_ROOT}/decompress.c
    ${BZIP2_ROOT}/huffman.c
    ${BZIP2_ROOT}/crctable.c
    ${BZIP2_ROOT}/randtable.c
)
target_include_directories(bzip2_static PUBLIC ${BZIP2_ROOT})
target_compile_options(bzip2_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})

set(LIBARCHIVE_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libarchive)
add_library(libarchive_static STATIC
    ${LIBARCHIVE_ROOT}/archive_acl.c
    ${LIBARCHIVE_ROOT}/archive_blake2s_ref.c
    ${LIBARCHIVE_ROOT}/archive_blake2sp_ref.c
    ${LIBARCHIVE_ROOT}/archive_check_magic.c
    ${LIBARCHIVE_ROOT}/archive_crc32.c
    ${LIBARCHIVE_ROOT}/archive_entry.c
    ${LIBARCHIVE_ROOT}/archive_entry_sparse.c
    ${LIBARCHIVE_ROOT}/archive_entry_xattr.c
    ${LIBARCHIVE_ROOT}/archive_ppmd7.c
    ${LIBARCHIVE_ROOT}/archive_random.c
    ${LIBARCHIVE_ROOT}/archive_read.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_bzip2.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_gzip.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_xz.c
    ${LIBARCHIVE_ROOT}/archive_read_support_filter_zstd.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_7zip.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_rar.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_rar5.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_raw.c
    ${LIBARCHIVE_ROOT}/archive_read_support_format_tar.c
    ${LIBARCHIVE_ROOT}/archive_string.c
    ${LIBARCHIVE_ROOT}/archive_string_sprintf.c
    ${LIBARCHIVE_ROOT}/archive_time.c
    ${LIBARCHIVE_ROOT}/archive_util.c
    ${LIBARCHIVE_ROOT}/archive_virtual.c
)
target_include_directories(libarchive_static PUBLIC ${LIBARCHIVE_ROOT})
target_compile_definitions(libarchive_static PRIVATE
    PLATFORM_CONFIG_H="archive_config.h"
)
target_compile_options(libarchive_static PRIVATE ${CIA3DS_VENDORED_WARNINGS})
target_link_libraries(libarchive_static PUBLIC
    lzma_static
    zstd_static
    bzip2_static
    z
)

#-----------------------------------------------------------------------------
# Our code: NCCH-flags patcher, NDS core (secure-area via the vendored
# ndstool_static above, DSi modcrypt in patch/nds_modcrypt.c) and the
# JNI surface.
#-----------------------------------------------------------------------------
add_library(cia3ds SHARED
    jni/bundle_jni.cpp
    jni/cia3ds_jni.cpp
    jni/nds_jni.cpp
    jni/wiiu_jni.cpp
    wiiu/wud_image.cpp
    wiiu/wiiu_disc.cpp
    wiiu/wiiu_folders.cpp
    wiiu/wiiu_ops.cpp
    wiiu/wiiu_wua.cpp
    jni/metadata_sniff.cpp
    jni/twl_cia.cpp
    jni/archive_core.cpp
    jni/archive_jni.cpp
    patch/ncch_flags.c
    patch/nds_core.cpp
    patch/nds_modcrypt.c
    patch/iconv_shim.c
)
target_include_directories(cia3ds PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/patch
    ${CTRTOOL_ROOT}/src
    ${MAKEROM_ROOT}/src
)
target_link_libraries(cia3ds PRIVATE
    ctrtool_static
    makerom_static
    mbedtls_static
    ndstool_static
    zstd_static
    zarchive_static
    libarchive_static
    cia3ds_hw_aes_static
    log
    android
)

# Strip release builds.
set_target_properties(cia3ds PROPERTIES
    LINK_FLAGS_RELEASE "-Wl,--gc-sections -Wl,--strip-all"
)
