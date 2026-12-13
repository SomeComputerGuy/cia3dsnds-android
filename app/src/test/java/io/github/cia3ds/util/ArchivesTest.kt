// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.util

import io.github.cia3ds.jni.ArchiveStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ArchivesTest {

    // --- detection: magic decides, the name covers the rest, ROM
    // names keep priority ---

    private fun head(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun tarHead(): ByteArray {
        val buf = ByteArray(512)
        "ustar".toByteArray(Charsets.US_ASCII).copyInto(buf, 257)
        return buf
    }

    @Test
    fun zipMagicGoesToZipReaderWhateverTheName() {
        assertEquals(ArchiveKind.Zip, detectArchiveKind(head(0x50, 0x4B, 0x03, 0x04), "game.rar"))
        assertEquals(ArchiveKind.Zip, detectArchiveKind(head(0x50, 0x4B, 0x05, 0x06), "game.bin"))
        assertEquals(ArchiveKind.Zip, detectArchiveKind(head(0x50, 0x4B, 0x03, 0x04), null))
    }

    @Test
    fun nativeMagicsGoToNativeReader() {
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x1F, 0x8B), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x42, 0x5A, 0x68), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x28, 0xB5, 0x2F, 0xFD), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(tarHead(), "game.bin"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(tarHead(), null))
    }

    @Test
    fun tarMagicNeedsUstarAtOffset257() {
        // "ustar" too early (a text file mentioning it) is not tar.
        val early = ByteArray(512)
        "ustar".toByteArray(Charsets.US_ASCII).copyInto(early, 0)
        assertNull(detectArchiveKind(early, "game.bin"))
        // A head shorter than the field cannot carry the magic.
        assertNull(detectArchiveKind(head(0x75, 0x73, 0x74), "game.bin"))
    }

    @Test
    fun romNamesKeepPriorityOverArchiveMagic() {
        val zipHead = head(0x50, 0x4B, 0x03, 0x04)
        assertNull(detectArchiveKind(zipHead, "game.nds"))
        assertNull(detectArchiveKind(zipHead, "game.cia"))
        assertNull(detectArchiveKind(zipHead, "folder/game.dsi"))
        // ...but a compressed ROM is an archive, not a ROM name.
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x1F, 0x8B), "game.nds.gz"))
    }

    @Test
    fun nameFallbackCoversTheMagiclessFormats() {
        val zeros = ByteArray(512)
        assertEquals(ArchiveKind.Zip, detectArchiveKind(zeros, "game.zip"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(zeros, "game.tar"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(zeros, "game.7z"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(zeros, "game.lzma"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(zeros, "game.tar.lzma"))
        // A short head under an archive name still picks by name.
        assertEquals(ArchiveKind.Zip, detectArchiveKind(head(0x50), "game.zip"))
        assertEquals(ArchiveKind.Native, detectArchiveKind(ByteArray(0), "game.xz"))
    }

    @Test
    fun weakLzmaMagicAloneIsNotAnArchive() {
        // 5D 00 00 is a plausible LZMA-alone props header, but too
        // weak to find on its own: the extension must say so.
        assertNull(detectArchiveKind(head(0x5D, 0x00, 0x00), "game.bin"))
        assertNull(detectArchiveKind(head(0x5D, 0x00, 0x00), null))
        assertEquals(ArchiveKind.Native, detectArchiveKind(head(0x5D, 0x00, 0x00), "game.lzma"))
    }

    @Test
    fun unknownBytesUnderUnknownNameAreNotAnArchive() {
        assertNull(detectArchiveKind(ByteArray(512), "game.txt"))
        assertNull(detectArchiveKind(ByteArray(0), null))
        assertNull(detectArchiveKind(ByteArray(0), "game.bin"))
    }

    // --- picked names: archive suffixes, multi-volume, split ---

    @Test
    fun classifyPickedNameArchives() {
        val archiveNames = listOf(
            "game.zip", "game.7z", "game.rar", "game.tar",
            "game.tar.gz", "game.tgz", "game.tar.bz2", "game.tbz", "game.tbz2",
            "game.tar.xz", "game.txz", "game.tar.zst", "game.tzst", "game.tar.lzma",
            "game.gz", "game.bz2", "game.xz", "game.lzma", "game.zst",
            "game.nds.gz", "GAME.TAR.GZ", "folder/game.7z",
        )
        archiveNames.forEach { name ->
            assertEquals(name, PickFileKind.Archive, classifyPickedName(name))
        }
    }

    @Test
    fun classifyPickedNameRomPriorityAndUnsupported() {
        assertEquals(PickFileKind.Supported, classifyPickedName("game.nds"))
        assertEquals(PickFileKind.Supported, classifyPickedName("game.dsi"))
        assertEquals(PickFileKind.Supported, classifyPickedName("game.srl"))
        assertEquals(PickFileKind.Supported, classifyPickedName("game.cia"))
        assertEquals(PickFileKind.Supported, classifyPickedName("game.3ds"))
        assertEquals(PickFileKind.Unsupported, classifyPickedName("game.txt"))
        assertEquals(PickFileKind.Unsupported, classifyPickedName(null))
        // A trailing unknown suffix is not an archive name.
        assertEquals(PickFileKind.Unsupported, classifyPickedName("game.zipx"))
        assertEquals(PickFileKind.Unsupported, classifyPickedName("game.tarx"))
    }

    @Test
    fun multiVolumeNamesAreArchivesAndRefusedByName() {
        val volumes = listOf(
            "game.part1.rar", "game.part12.rar", "game.r00", "game.r99",
            "game.7z.001", "game.zip.001", "game.tar.001", "game.rar.001",
            "game.z01", "GAME.PART2.RAR",
        )
        volumes.forEach { name ->
            assertEquals(name, PickFileKind.Archive, classifyPickedName(name))
            assertTrue(name, name.isMultiVolumeArchiveName())
        }
        // Single-volume spellings, and a volume-looking middle, are not.
        assertFalse("game.rar".isMultiVolumeArchiveName())
        assertFalse("game.7z".isMultiVolumeArchiveName())
        assertFalse("part1.game.rar".isMultiVolumeArchiveName())
        assertFalse("game.zip".isMultiVolumeArchiveName())
    }

    @Test
    fun containerMultiVolumeNamesRefuseByNameBareOnesDoNot() {
        // The scan's upfront refusal is container-named volumes
        // only: a bare ".r00" / ".z01" reaches the head-bytes magic
        // gate, so a tar/7z merely renamed with a bare suffix is
        // not refused unread (isMultiVolumeArchiveName above still
        // classifies both spellings as archive picks).
        val containers = listOf(
            "game.part1.rar", "game.part12.rar", "game.7z.001",
            "game.zip.001", "game.tar.001", "game.rar.001", "GAME.PART2.RAR",
        )
        containers.forEach { name ->
            assertTrue(name, name.isContainerMultiVolumeArchiveName())
        }
        // Bare volumes and plain containers are not refused by name.
        assertFalse("game.r00".isContainerMultiVolumeArchiveName())
        assertFalse("game.z01".isContainerMultiVolumeArchiveName())
        assertFalse("game.zip".isContainerMultiVolumeArchiveName())
        assertFalse("game.rar".isContainerMultiVolumeArchiveName())
        assertFalse("game.7z".isContainerMultiVolumeArchiveName())
    }

    @Test
    fun spannedZipHeadPicksNoReaderWhateverTheName() {
        val spanned = head(0x50, 0x4B, 0x07, 0x08)
        assertTrue(isSpannedZipHead(spanned))
        assertFalse(isSpannedZipHead(head(0x50, 0x4B, 0x03, 0x04)))
        assertFalse(isSpannedZipHead(head(0x50, 0x4B)))
        // No reader is picked for a lone first segment -- in
        // particular a ".zip" name no longer selects the zip
        // reader (scanArchive refuses it MultiVolume by the head).
        assertNull(detectArchiveKind(spanned, "game.zip"))
        assertNull(detectArchiveKind(spanned, "game.bin"))
        assertNull(detectArchiveKind(spanned, null))
    }

    @Test
    fun bareZ64IsAnN64RomNotAMultiVolumeArchive() {
        // ".z64" is the N64 ROM extension: by name alone it is an
        // ordinary unsupported file (never a multi-volume archive
        // pick, a skipped archive or a zip-icon tile), while its
        // bare volume suffix is still there for the scan's magic
        // check (bareVolumeMagicMatches above).
        assertEquals(PickFileKind.Unsupported, classifyPickedName("mario.z64"))
        assertFalse("mario.z64".isMultiVolumeArchiveName())
        assertTrue("mario.z64".hasBareMultiVolumeSuffix())
        assertEquals(ArchiveIconKind.Unknown, archiveIconKindOf("mario.z64"))
        val split = multiPickSplit(listOf("mario.z64", "game.r00", "a.nds"))
        assertEquals(listOf(2), split.supportedIndices)
        assertEquals(listOf(1), split.skippedArchiveIndices)
        assertEquals(listOf(0), split.skippedUnsupportedIndices)
    }

    @Test
    fun multiPickSplitSkipsArchivesNeverExpandsThem() {
        val split = multiPickSplit(listOf("a.nds", "b.7z", "c.txt", "d.cia", "e.tar.gz", null))
        assertEquals(listOf(0, 3), split.supportedIndices)
        assertEquals(listOf(1, 4), split.skippedArchiveIndices)
        assertEquals(listOf(2, 5), split.skippedUnsupportedIndices)
    }

    // --- name derivation and sanitising ---

    @Test
    fun groupedBaseNameStripsEveryArchiveSuffix() {
        assertEquals("game", archiveGroupedBaseName("game.tar.gz"))
        assertEquals("game", archiveGroupedBaseName("game.zip"))
        assertEquals("game", archiveGroupedBaseName("game.7z"))
        assertEquals("my.game", archiveGroupedBaseName("my.game.tar.bz2"))
        assertEquals("game.nds", archiveGroupedBaseName("game.nds.gz"))
        assertEquals("archive", archiveGroupedBaseName("archive"))
        assertEquals("archive", archiveGroupedBaseName(".zip"))
        // A name that is only dots beside its suffix strips to a
        // dot segment, which falls back like a blank base.
        assertEquals("archive", archiveGroupedBaseName("..zip"))
        assertEquals("archive", archiveGroupedBaseName("...zip"))
        assertEquals("game", archiveGroupedBaseName("folder/game.tar.xz"))
    }

    @Test
    fun archiveIconKindFollowsEveryListedSuffix() {
        // Compressed tars take their compression's kind.
        assertEquals(ArchiveIconKind.Tgz, archiveIconKindOf("game.tar.gz"))
        assertEquals(ArchiveIconKind.Tgz, archiveIconKindOf("game.tgz"))
        assertEquals(ArchiveIconKind.Bz2, archiveIconKindOf("game.tar.bz2"))
        assertEquals(ArchiveIconKind.Bz2, archiveIconKindOf("game.tbz2"))
        assertEquals(ArchiveIconKind.Bz2, archiveIconKindOf("game.tbz"))
        assertEquals(ArchiveIconKind.Xz, archiveIconKindOf("game.tar.xz"))
        assertEquals(ArchiveIconKind.Xz, archiveIconKindOf("game.txz"))
        assertEquals(ArchiveIconKind.Zst, archiveIconKindOf("game.tar.zst"))
        assertEquals(ArchiveIconKind.Zst, archiveIconKindOf("game.tzst"))
        assertEquals(ArchiveIconKind.Lzma, archiveIconKindOf("game.tar.lzma"))
        // Plain containers.
        assertEquals(ArchiveIconKind.Zip, archiveIconKindOf("game.zip"))
        assertEquals(ArchiveIconKind.SevenZ, archiveIconKindOf("game.7z"))
        assertEquals(ArchiveIconKind.Rar, archiveIconKindOf("game.rar"))
        assertEquals(ArchiveIconKind.Tar, archiveIconKindOf("game.tar"))
        // Lone compression suffixes.
        assertEquals(ArchiveIconKind.Gz, archiveIconKindOf("game.nds.gz"))
        assertEquals(ArchiveIconKind.Bz2, archiveIconKindOf("game.bz2"))
        assertEquals(ArchiveIconKind.Xz, archiveIconKindOf("game.xz"))
        assertEquals(ArchiveIconKind.Lzma, archiveIconKindOf("game.lzma"))
        assertEquals(ArchiveIconKind.Zst, archiveIconKindOf("game.zst"))
        // Case and path segments do not change the kind.
        assertEquals(ArchiveIconKind.SevenZ, archiveIconKindOf("folder/GAME.7Z"))
    }

    @Test
    fun archiveIconKindFollowsMultiVolumeNames() {
        assertEquals(ArchiveIconKind.SevenZ, archiveIconKindOf("game.7z.001"))
        assertEquals(ArchiveIconKind.Tar, archiveIconKindOf("game.tar.001"))
        assertEquals(ArchiveIconKind.Zip, archiveIconKindOf("game.zip.001"))
        assertEquals(ArchiveIconKind.Zip, archiveIconKindOf("game.z01"))
        assertEquals(ArchiveIconKind.Rar, archiveIconKindOf("game.rar.001"))
        assertEquals(ArchiveIconKind.Rar, archiveIconKindOf("game.r00"))
        assertEquals(ArchiveIconKind.Rar, archiveIconKindOf("game.part1.rar"))
    }

    @Test
    fun archiveIconKindIsUnknownForUnmatchedNames() {
        // An archive accepted by its head bytes under another name
        // gets no guessed format label.
        assertEquals(ArchiveIconKind.Unknown, archiveIconKindOf("comic.cbr"))
        assertEquals(ArchiveIconKind.Unknown, archiveIconKindOf("dump.bin"))
        assertEquals(ArchiveIconKind.Unknown, archiveIconKindOf("game.nds"))
        assertEquals(ArchiveIconKind.Unknown, archiveIconKindOf(null))
    }

    @Test
    fun rawEntryNameStripsOneCompressionSuffix() {
        assertEquals("game.nds", rawArchiveEntryName("game.nds.gz"))
        assertEquals("game.nds", rawArchiveEntryName("game.nds.xz"))
        assertEquals("game.dsi", rawArchiveEntryName("game.dsi.zst"))
        assertEquals("data", rawArchiveEntryName("data.bz2"))
        assertEquals("game", rawArchiveEntryName("game.lzma"))
        assertEquals("archive", rawArchiveEntryName(".gz"))
        assertEquals("archive", rawArchiveEntryName(""))
        // No compression suffix: the name stands whole.
        assertEquals("game.nds", rawArchiveEntryName("game.nds"))
        assertEquals("game.NDS", rawArchiveEntryName("game.NDS.GZ"))
    }

    @Test
    fun sanitizeTakesOnlyTheLastSegment() {
        assertEquals("evil.nds", sanitizeArchiveEntryName("../evil.nds", "archive"))
        assertEquals("game.cia", sanitizeArchiveEntryName("/abs/game.cia", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("a\\b\\game.nds", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("a/b/../../game.nds", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("a\\..\\game.nds", "archive"))
    }

    @Test
    fun sanitizeFallsBackOnEmptyDotNames() {
        assertEquals("fallback", sanitizeArchiveEntryName("..", "fallback"))
        assertEquals("fallback", sanitizeArchiveEntryName(".", "fallback"))
        assertEquals("fallback", sanitizeArchiveEntryName("", "fallback"))
        assertEquals("fallback", sanitizeArchiveEntryName("/", "fallback"))
        assertEquals("fallback", sanitizeArchiveEntryName("a/b/..", "fallback"))
        assertEquals("fallback", sanitizeArchiveEntryName("\\\\", "fallback"))
    }

    @Test
    fun sanitizeStripsControlCharacters() {
        assertEquals("game.nds", sanitizeArchiveEntryName("ga\u0000me\u001F.nds", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("game.nds\u0007", "archive"))
        assertEquals("ab.nds", sanitizeArchiveEntryName("a\u007Fb.nds", "archive"))
        // The bidi marks the panel escape masks, direction marks
        // included, strip here too.
        assertEquals("game.nds", sanitizeArchiveEntryName("ga\u061Cme\u200E.nds", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("\u200Fgame.nds\u206A", "archive"))
        assertEquals("game.nds", sanitizeArchiveEntryName("ga\u2066me\u206F.nds", "archive"))
        // The fallback obeys the same contract: a fallback carrying
        // control characters (an archive display name can) is
        // filtered before it lands as the entry's name.
        assertEquals("fallback", sanitizeArchiveEntryName("..", "fall\u0007back"))
        assertEquals("fallback", sanitizeArchiveEntryName("", "\u0000fallback\u007F"))
    }

    @Test
    fun sanitizeCapsAt255Utf8BytesKeepingTheExtension() {
        val longStem = "a".repeat(300) + ".nds"
        val capped = sanitizeArchiveEntryName(longStem, "archive")
        assertEquals(255, capped.toByteArray(Charsets.UTF_8).size)
        assertTrue(capped.endsWith(".nds"))
        // Multi-byte stem characters are dropped whole, never split.
        val cjkStem = "ゲ".repeat(120) + ".cia"
        val cappedCjk = sanitizeArchiveEntryName(cjkStem, "archive")
        assertTrue(cappedCjk.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(cappedCjk.endsWith(".cia"))
        assertEquals(cappedCjk, String(cappedCjk.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        // Short names pass through untouched.
        assertEquals("game.nds", sanitizeArchiveEntryName("game.nds", "archive"))
    }

    @Test
    fun sanitizeCapsHostileLongNamesInOnePass() {
        // A crafted tens-of-KiB name still caps at 255 UTF-8 bytes,
        // extension kept, whatever the stem is made of.
        val ascii = sanitizeArchiveEntryName("a".repeat(60_000) + ".nds", "archive")
        assertEquals(255, ascii.toByteArray(Charsets.UTF_8).size)
        assertTrue(ascii.endsWith(".nds"))
        // Surrogate-pair characters are dropped whole, never split.
        val emoji = sanitizeArchiveEntryName("🎮".repeat(2_000) + ".cia", "archive")
        assertTrue(emoji.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(emoji.endsWith(".cia"))
        assertEquals(emoji, String(emoji.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        // An absurd extension leaves no room for a stem: the whole
        // name caps at 255 bytes instead.
        val absurdExt = sanitizeArchiveEntryName("a." + "x".repeat(60_000), "archive")
        assertTrue(absurdExt.toByteArray(Charsets.UTF_8).size <= 255)
        // A long path prefix does not change the leaf.
        assertEquals(
            "game.nds",
            sanitizeArchiveEntryName("x".repeat(60_000) + "/game.nds", "archive"),
        )
    }

    // --- refusal mapping from every native status ---

    @Test
    fun refusalMappingCoversEveryArchiveStatus() {
        assertNull(refusalForArchiveStatus(ArchiveStatus.OK))
        assertEquals(ArchiveRefusal.Unsupported, refusalForArchiveStatus(ArchiveStatus.NOT_ARCHIVE))
        assertEquals(ArchiveRefusal.Encrypted, refusalForArchiveStatus(ArchiveStatus.ENCRYPTED))
        assertEquals(ArchiveRefusal.MultiVolume, refusalForArchiveStatus(ArchiveStatus.MULTI_VOLUME))
        assertEquals(ArchiveRefusal.DictionaryTooLarge, refusalForArchiveStatus(ArchiveStatus.DICT_TOO_LARGE))
        assertEquals(ArchiveRefusal.Damaged, refusalForArchiveStatus(ArchiveStatus.CORRUPT))
        assertEquals(ArchiveRefusal.Unreadable, refusalForArchiveStatus(ArchiveStatus.NEEDS_SEEK))
        assertEquals(ArchiveRefusal.TooManyEntries, refusalForArchiveStatus(ArchiveStatus.TOO_MANY_ENTRIES))
        assertEquals(ArchiveRefusal.EntryTooLarge, refusalForArchiveStatus(ArchiveStatus.ENTRY_TOO_LARGE))
        assertNull(refusalForArchiveStatus(ArchiveStatus.CANCELLED))
        assertEquals(ArchiveRefusal.Unreadable, refusalForArchiveStatus(ArchiveStatus.IO_ERROR))
        assertEquals(ArchiveRefusal.Unsupported, refusalForArchiveStatus(ArchiveStatus.UNSUPPORTED))
        // Unknown codes never read as a guessed success.
        assertEquals(ArchiveRefusal.Unreadable, refusalForArchiveStatus(99))
        assertEquals(ArchiveRefusal.Unreadable, refusalForArchiveStatus(-1))
    }

    @Test
    fun streamableStageNeedsTwiceTheReportedSizeFree() {
        // Exactly twice the reported size stages; anything less
        // streams in place instead.
        assertTrue(streamableArchiveStageHasRoom(100L, 200L))
        assertTrue(streamableArchiveStageHasRoom(100L, 1000L))
        assertFalse(streamableArchiveStageHasRoom(100L, 199L))
        assertFalse(streamableArchiveStageHasRoom(100L, 100L))
        assertFalse(streamableArchiveStageHasRoom(100L, 99L))
        // No reported size, nothing reported free, or free space
        // that cannot be measured never stages.
        assertFalse(streamableArchiveStageHasRoom(0L, 1000L))
        assertFalse(streamableArchiveStageHasRoom(-1L, 1000L))
        assertFalse(streamableArchiveStageHasRoom(100L, null))
        // Overflow-free at the extremes: half the range free still
        // stages a half-range archive, a full-range one never does.
        assertTrue(
            streamableArchiveStageHasRoom(Long.MAX_VALUE / 2, Long.MAX_VALUE),
        )
        assertFalse(streamableArchiveStageHasRoom(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test
    fun sevenZipHeadChecksTheSignatureAndNothingElse() {
        val signature = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)
        assertTrue(isSevenZipHead(signature))
        // Trailing bytes past the signature do not matter.
        assertTrue(isSevenZipHead(signature + byteArrayOf(0, 1, 2)))
        // Short, empty and one-byte-off heads are not 7z.
        assertFalse(isSevenZipHead(signature.copyOf(5)))
        assertFalse(isSevenZipHead(ByteArray(0)))
        assertFalse(isSevenZipHead(ByteArray(6)))
        val offByOne = signature.copyOf()
        offByOne[5] = 0x1D
        assertFalse(isSevenZipHead(offByOne))
    }

    @Test
    fun bareVolumeMagicMatchesOnlyItsOwnFamily() {
        val rarHead = head(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01)
        val splitZipHead = head(0x50, 0x4B, 0x07, 0x08)
        val localZipHead = head(0x50, 0x4B, 0x03, 0x04)
        // An N64 ROM's leading bytes are neither family's magic.
        val n64Head = head(0x40, 0x12, 0x37, 0x80)
        assertTrue(bareVolumeMagicMatches(rarHead, "game.r00"))
        assertTrue(bareVolumeMagicMatches(splitZipHead, "game.z01"))
        assertTrue(bareVolumeMagicMatches(localZipHead, "game.z64"))
        assertTrue(bareVolumeMagicMatches(head(0x50, 0x4B, 0x05, 0x06), "game.z01"))
        assertFalse(bareVolumeMagicMatches(n64Head, "mario.z64"))
        // A bare 2-byte "PK" is no longer enough: the zip magic is
        // the full 4-byte signatures above.
        assertFalse(bareVolumeMagicMatches(head(0x50, 0x4B), "game.z01"))
        assertFalse(bareVolumeMagicMatches(head(0x50, 0x4B, 0x03), "game.z01"))
        // The other family's magic does not confirm a bare name.
        assertFalse(bareVolumeMagicMatches(rarHead, "game.z01"))
        assertFalse(bareVolumeMagicMatches(splitZipHead, "game.r00"))
        // No bare suffix, no name, no head: nothing matches.
        assertFalse(bareVolumeMagicMatches(rarHead, "game.rar"))
        assertFalse(bareVolumeMagicMatches(rarHead, null))
        assertFalse(bareVolumeMagicMatches(ByteArray(0), "game.r00"))
    }

    @Test
    fun zipReaderErrorTextMapsToRefusals() {
        assertEquals(ArchiveRefusal.Encrypted, zipRefusalForMessage("encrypted ZIP entry not supported"))
        assertEquals(ArchiveRefusal.Encrypted, zipRefusalForMessage("Encrypted ZIP entries not supported"))
        assertEquals(ArchiveRefusal.Unsupported, zipRefusalForMessage("unsupported compression method"))
        assertEquals(ArchiveRefusal.Unsupported, zipRefusalForMessage("invalid compression method"))
        assertNull(zipRefusalForMessage("invalid CEN header (bad signature)"))
        assertNull(zipRefusalForMessage(null))
    }

    @Test
    fun archiveMiBDividesWholeMebibytes() {
        assertEquals(0L, archiveMiB(1024L * 1024L - 1))
        assertEquals(1L, archiveMiB(1024L * 1024L))
        assertEquals(1536L, archiveMiB(1536L * 1024L * 1024L))
    }

    // --- the shared entry-temp helper and the carried reader kind ---

    @Test
    fun sharedEntryTempNameSanitizesAndKeepsExtension() {
        // Traversal, a backslash path and a control character all
        // collapse through the one sanitiser both readers share.
        val evil = archiveEntryTempFile(File("/tmp"), "../a\\ga\u0000me.nds")
        assertTrue(evil.name, evil.name.endsWith(".nds"))
        assertFalse(evil.name, evil.name.contains("ga"))
        // A long CJK name keeps its extension within the cap.
        val cjk = archiveEntryTempFile(File("/tmp"), "ゲ".repeat(120) + ".cia")
        assertTrue(cjk.name, cjk.name.endsWith(".cia"))
        // No extension: the bare UUID, no dot appended.
        val bare = archiveEntryTempFile(File("/tmp"), "README")
        assertFalse(bare.name, bare.name.contains("."))
    }

    @Test
    fun readerScansStampTheKindOnTheirEntries() {
        // Every entry a reader scan produces carries that reader's
        // kind, so extraction dispatches without re-reading head
        // bytes (the native reader stamps ArchiveKind.Native the
        // same way in NativeArchive).
        val seekable = scanSeekable(plainZipBytes())
        assertEquals(ArchiveKind.Zip, seekable.single().kind)
        val streamed = runBlocking {
            scanZipEntries(ByteArrayInputStream(plainZipBytes()))
        }
        assertEquals(ArchiveKind.Zip, streamed.single().kind)
        assertEquals(
            ArchiveKind.Native,
            ArchiveEntryInfo("game.nds", 1L, 0, kind = ArchiveKind.Native).kind,
        )
    }

    // --- space charges with zipTemp / stagedArchiveBytes ---

    @Test
    fun zipTempAddsOneTempCopyToTheBase() {
        val direct = spaceChargeBytes(100L, isNds = false)
        assertEquals(200L to 100L, direct)
        val archived = spaceChargeBytes(100L, isNds = false, zipTemp = true)
        assertEquals(300L to 100L, archived)
        assertEquals(
            SPACE_HEADROOM_MULTIPLIER + EXTRA_COPY_MULTIPLIER,
            spaceHeadroomMultiplier(isNds = false, zipTemp = true),
            0.0,
        )
    }

    @Test
    fun stagedArchiveBytesRideTheCacheSide() {
        val plain = spaceChargeBytes(100L, isNds = false, zipTemp = true)
        val staged = spaceChargeBytes(100L, isNds = false, zipTemp = true, stagedArchiveBytes = 50L)
        assertEquals(plain.first + 50L to plain.second, staged)
        // A negative staged length is no copy at all.
        assertEquals(plain, spaceChargeBytes(100L, isNds = false, zipTemp = true, stagedArchiveBytes = -5L))
    }

    @Test
    fun unknownInputSizeChargesOnlyAMeasuredStage() {
        assertEquals(0L to 0L, spaceChargeBytes(-1L, isNds = false, zipTemp = true))
        assertEquals(50L to 0L, spaceChargeBytes(-1L, isNds = false, stagedArchiveBytes = 50L))
    }

    // --- the zip reader itself: readable, encrypted, unreadable method ---

    private fun plainZipBytes(entryName: String = "game.nds", dataSize: Int = 300): ByteArray {
        val data = ByteArray(dataSize) { (it % 251).toByte() }
        val crc = CRC32().apply { update(data) }.value
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            val entry = ZipEntry(entryName)
            entry.method = ZipEntry.STORED
            entry.size = data.size.toLong()
            entry.crc = crc
            zip.putNextEntry(entry)
            zip.write(data)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun readableZipScansAsBeforeWithPrefixAndSize() {
        val entries = runBlocking { scanZipEntries(ByteArrayInputStream(plainZipBytes())) }
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("game.nds", entry.name)
        assertEquals(300L, entry.size)
        assertEquals(0, entry.index)
        // Shorter than the retained header: the short bytes are the prefix.
        assertEquals(300, entry.prefix?.size)
    }

    @Test
    fun encryptedZipRefusesAsEncryptedInsteadOfReadingEmpty() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/zip/encrypted.zip")) {
            "encrypted zip fixture missing"
        }.readBytes()
        assertTrue(bytes.size < 4 * 1024)
        try {
            runBlocking { scanZipEntries(ByteArrayInputStream(bytes)) }
            fail("encrypted zip must refuse, not scan empty")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.Encrypted, e.refusal)
        }
    }

    @Test
    fun unsupportedMethodZipRefusesAsUnsupported() {
        // A stored zip re-labelled bzip2 method (12) in both headers:
        // java.util.zip cannot read that method, and the scan must
        // refuse it instead of returning an empty index.
        val bytes = plainZipBytes()
        patchZipMethod(bytes, 12)
        try {
            runBlocking { scanZipEntries(ByteArrayInputStream(bytes)) }
            fail("unsupported-method zip must refuse, not scan empty")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.Unsupported, e.refusal)
        }
    }

    // --- the seekable (central directory) scan: the same refusals and
    // name policy as the streaming scan, over a plain ZipFile ---

    private fun zipBytesOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun scanSeekable(
        bytes: ByteArray,
        fallbackBase: String = "archive",
        maxEntries: Int = MAX_ARCHIVE_ENTRIES,
        prefixBudgetBytes: Int = MAX_RETAINED_PREFIX_BYTES,
        maxEntryBytes: Long = MAX_ARCHIVE_ENTRY_BYTES,
        tileBudget: TileCaptureBudget = TileCaptureBudget(proxy = false),
    ): List<ArchiveEntryInfo> {
        val file = File.createTempFile("arc-zip-test", ".zip")
        try {
            file.writeBytes(bytes)
            // The host ZipFile refuses an encrypted or bad-method
            // central directory at open; open through the production
            // open (openZipFileOrRefuse), which maps that refusal
            // the same way the SAF glue does.
            val zip = requireNotNull(openZipFileOrRefuse(file)) {
                "test zip must open"
            }
            return zip.use {
                runBlocking {
                    scanSeekableZipEntries(
                        it, fallbackBase, maxEntries, prefixBudgetBytes,
                        maxEntryBytes, tileBudget,
                    )
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun seekableReadableZipScansWithPrefixAndSize() {
        val entries = scanSeekable(plainZipBytes())
        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals("game.nds", entry.name)
        assertEquals(300L, entry.size)
        assertEquals(0, entry.index)
        assertEquals(300, entry.prefix?.size)
    }

    // --- per-entry tile captures: banner windows and their budgets ---

    // A synthetic ROM: patterned bytes with the banner offset
    // (little-endian at 0x68) pointing at a distinct banner span.
    private fun syntheticRom(bannerOff: Int = 0x400): ByteArray {
        val data = ByteArray(bannerOff + NDS_BANNER_BYTES + 100) { (it % 251).toByte() }
        data[0x68] = (bannerOff and 0xFF).toByte()
        data[0x69] = ((bannerOff shr 8) and 0xFF).toByte()
        data[0x6A] = ((bannerOff shr 16) and 0xFF).toByte()
        data[0x6B] = ((bannerOff shr 24) and 0xFF).toByte()
        return data
    }

    @Test
    fun bannerOffsetReadsHeaderFieldOrNull() {
        assertNull(ndsBannerOffset(ByteArray(0x100)))
        assertEquals(0x400, ndsBannerOffset(syntheticRom().copyOf(NDS_HEADER_PREFIX_BYTES)))
        val noBanner = syntheticRom(bannerOff = 0x400).copyOf(NDS_HEADER_PREFIX_BYTES)
        noBanner[0x68] = 0; noBanner[0x69] = 0; noBanner[0x6A] = 0; noBanner[0x6B] = 0
        assertNull(ndsBannerOffset(noBanner))
    }

    @Test
    fun streamingScanCapturesBannerWindow() {
        val rom = syntheticRom()
        val entries = runBlocking {
            scanZipEntries(ByteArrayInputStream(zipBytesOf("game.nds" to rom)))
        }
        val entry = entries.single()
        assertEquals(NDS_HEADER_PREFIX_BYTES, entry.prefix?.size)
        assertArrayEquals(
            rom.copyOfRange(0x400, 0x400 + NDS_BANNER_BYTES),
            entry.banner,
        )
    }

    @Test
    fun seekableScanCapturesBannerWindow() {
        val rom = syntheticRom()
        val entry = scanSeekable(zipBytesOf("game.nds" to rom)).single()
        assertEquals(NDS_HEADER_PREFIX_BYTES, entry.prefix?.size)
        assertArrayEquals(
            rom.copyOfRange(0x400, 0x400 + NDS_BANNER_BYTES),
            entry.banner,
        )
    }

    @Test
    fun seekableCaptureStopsWhenExtraBudgetSpent() {
        val rom = syntheticRom()
        val bytes = zipBytesOf("game.nds" to rom)
        val entry = scanSeekable(
            bytes,
            tileBudget = TileCaptureBudget(proxy = false, extraBytesCap = 0L),
        ).single()
        assertEquals(NDS_HEADER_PREFIX_BYTES, entry.prefix?.size)
        assertNull(entry.banner)
    }

    @Test
    fun streamingScanWithoutBannerOffsetKeepsHeaderOnly() {
        val rom = syntheticRom()
        rom[0x68] = 0; rom[0x69] = 0; rom[0x6A] = 0; rom[0x6B] = 0
        val entry = runBlocking {
            scanZipEntries(ByteArrayInputStream(zipBytesOf("game.nds" to rom)))
        }.single()
        assertEquals(NDS_HEADER_PREFIX_BYTES, entry.prefix?.size)
        assertNull(entry.banner)
    }

    @Test
    fun tileBudgetRefusesPastEndCapAndProxyTime() {
        val header = syntheticRom().copyOf(NDS_HEADER_PREFIX_BYTES)
        // A banner ending past the per-entry cap is never asked for.
        val far = header.copyOf()
        val farOff = MAX_TILE_BANNER_END_BYTES
        far[0x68] = (farOff and 0xFF).toByte()
        far[0x69] = ((farOff shr 8) and 0xFF).toByte()
        far[0x6A] = ((farOff shr 16) and 0xFF).toByte()
        far[0x6B] = ((farOff shr 24) and 0xFF).toByte()
        assertNull(TileCaptureBudget(proxy = false).windowFor(far, -1L))
        // Proxy time: one slow capture past the total refuses the rest.
        val proxyBudget = TileCaptureBudget(proxy = true)
        assertNotNull(proxyBudget.windowFor(header, -1L))
        proxyBudget.noteCaptureTime(TILE_PROXY_TIME_BUDGET_MS + 1)
        assertNull(proxyBudget.windowFor(header, -1L))
        // Local scans charge no time.
        val localBudget = TileCaptureBudget(proxy = false)
        assertNotNull(localBudget.windowFor(header, -1L))
        localBudget.noteCaptureTime(TILE_PROXY_TIME_BUDGET_MS + 1)
        assertNotNull(localBudget.windowFor(header, -1L))
    }

    @Test
    fun seekableEncryptedZipRefusesAsEncrypted() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/zip/encrypted.zip")) {
            "encrypted zip fixture missing"
        }.readBytes()
        try {
            scanSeekable(bytes)
            fail("encrypted zip must refuse on the seekable scan too")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.Encrypted, e.refusal)
        }
    }

    @Test
    fun seekableUnsupportedMethodRefusesAsUnsupported() {
        val bytes = plainZipBytes()
        patchZipMethod(bytes, 12)
        try {
            scanSeekable(bytes)
            fail("unsupported-method zip must refuse on the seekable scan too")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.Unsupported, e.refusal)
        }
    }

    @Test
    fun seekableCorruptEntryKeepsTheEntryAndTheRestOfTheIndex() {
        // A deflated first entry whose compressed data is smashed:
        // nothing at scan time reads its bytes (no prefix is asked
        // for), so the central-directory entry (size known) and
        // the entries after it stay in the index instead of the
        // scan falling back to a partial streaming prefix.
        val badData = ByteArray(1000) { (it % 251).toByte() }
        val goodData = ByteArray(400) { (it % 251).toByte() }
        val bytes = zipBytesOf("bad.bin" to badData, "good.nds" to goodData)
        // First local header at 0: name length at 26, extra length
        // at 28, compressed data right after. 0xFF bytes open with
        // reserved deflate block type 3, which the inflater refuses.
        fun u16At(offset: Int) = (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        val dataStart = 30 + u16At(26) + u16At(28)
        for (i in dataStart until dataStart + 4) bytes[i] = 0xFF.toByte()
        val entries = scanSeekable(bytes)
        assertEquals(2, entries.size)
        assertEquals("bad.bin", entries[0].name)
        assertEquals(badData.size.toLong(), entries[0].size)
        assertNull(entries[0].prefix)
        assertEquals("good.nds", entries[1].name)
        assertEquals(NDS_HEADER_PREFIX_BYTES, entries[1].prefix?.size)
    }

    @Test
    fun zipNamesSanitizedTheSameInBothScans() {
        val bytes = zipBytesOf(
            "a\\b\\game.nds" to ByteArray(400),
            "ga\u0001me.cia" to ByteArray(400),
            "x".repeat(300) + ".cia" to ByteArray(10),
        )
        val seekable = scanSeekable(bytes)
        val streamed = runBlocking { scanZipEntries(ByteArrayInputStream(bytes)) }
        val expected = listOf("game.nds", "game.cia")
        assertEquals(expected, seekable.subList(0, 2).map { it.name })
        assertEquals(expected, streamed.subList(0, 2).map { it.name })
        // The 300-char stem caps at 255 UTF-8 bytes, extension kept.
        assertEquals(255, seekable[2].name.toByteArray(Charsets.UTF_8).size)
        assertTrue(seekable[2].name.endsWith(".cia"))
        assertEquals(seekable.map { it.name }, streamed.map { it.name })
    }

    @Test
    fun zipEntryCapRefusesTooManyEntriesInBothScans() {
        val bytes = zipBytesOf(
            "a.txt" to ByteArray(1),
            "b.txt" to ByteArray(1),
            "c.txt" to ByteArray(1),
        )
        try {
            scanSeekable(bytes, maxEntries = 2)
            fail("seekable scan past the entry cap must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.TooManyEntries, e.refusal)
        }
        try {
            runBlocking { scanZipEntries(ByteArrayInputStream(bytes), maxEntries = 2) }
            fail("streaming scan past the entry cap must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.TooManyEntries, e.refusal)
        }
        // Exactly at the cap scans fine.
        assertEquals(2, scanSeekable(bytes, maxEntries = 3).size - 1)

        // Directories count against the cap too, as the native core
        // counts every header: dir + two files is three entries
        // seen, past a cap of 2, in both scans.
        val withDir = zipBytesOf(
            "dir/" to ByteArray(0),
            "a.txt" to ByteArray(1),
            "b.txt" to ByteArray(1),
        )
        try {
            scanSeekable(withDir, maxEntries = 2)
            fail("seekable scan past the entry cap (directories counted) must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.TooManyEntries, e.refusal)
        }
        try {
            runBlocking { scanZipEntries(ByteArrayInputStream(withDir), maxEntries = 2) }
            fail("streaming scan past the entry cap (directories counted) must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.TooManyEntries, e.refusal)
        }
        // Three entries seen under a cap of 3 scan fine, and the
        // directory is of course not listed.
        assertEquals(
            1,
            runBlocking {
                scanZipEntries(ByteArrayInputStream(withDir), maxEntries = 3)
            }.size - 1,
        )
    }

    @Test
    fun retainedPrefixBudgetKeepsEntriesWithoutPrefixes() {
        val bytes = zipBytesOf(
            "one.nds" to ByteArray(400) { 1 },
            "two.nds" to ByteArray(400) { 2 },
        )
        // Room for exactly one header prefix: the second entry is
        // kept, prefix null (its verdict settles from the extract).
        for (entries in listOf(
            scanSeekable(bytes, prefixBudgetBytes = NDS_HEADER_PREFIX_BYTES),
            runBlocking {
                scanZipEntries(
                    ByteArrayInputStream(bytes),
                    prefixBudgetBytes = NDS_HEADER_PREFIX_BYTES,
                )
            },
        )) {
            assertEquals(2, entries.size)
            assertEquals(NDS_HEADER_PREFIX_BYTES, entries[0].prefix?.size)
            assertEquals(400L, entries[1].size)
            assertNull(entries[1].prefix)
        }
    }

    @Test
    fun entrySizeCapRefusesTooLargeEntriesInBothScans() {
        val bytes = plainZipBytes(dataSize = 300)
        // One byte past the cap refuses whole-archive, both scans.
        try {
            runBlocking {
                scanZipEntries(ByteArrayInputStream(bytes), maxEntryBytes = 299L)
            }
            fail("streaming scan past the entry cap must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.EntryTooLarge, e.refusal)
        }
        try {
            scanSeekable(bytes, maxEntryBytes = 299L)
            fail("seekable scan past the entry cap must refuse")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.EntryTooLarge, e.refusal)
        }
        // Exactly at the cap scans fine in both.
        assertEquals(
            300L,
            runBlocking {
                scanZipEntries(ByteArrayInputStream(bytes), maxEntryBytes = 300L)
            }.single().size,
        )
        assertEquals(300L, scanSeekable(bytes, maxEntryBytes = 300L).single().size)
    }

    @Test
    fun zipOpenRefusesEncryptedEntryBeforeAnyScan() {
        // Through the production open (openZipFileOrRefuse, the
        // staged and seekable SAF opens' own path): an encrypted
        // central directory refuses at ZipFile open, before any
        // scan or prefix budget (or no-prefix probe) is consulted.
        val bytes = requireNotNull(javaClass.getResourceAsStream("/zip/encrypted.zip")) {
            "encrypted zip fixture missing"
        }.readBytes()
        assertZipOpenRefusesEncrypted(bytes)
        // Same through a hand-patched encryption flag on a plain
        // entry: the patched central-directory flag refuses at
        // open the same way.
        val flagged = plainZipBytes(entryName = "game.cia", dataSize = 400)
        patchZipEncryptionFlag(flagged)
        assertZipOpenRefusesEncrypted(flagged)
        // And a plain entry under a zero prefix budget still scans:
        // the no-prefix probe reads (and discards) its first byte,
        // and the entry still indexes prefix-less.
        val plain = scanSeekable(plainZipBytes(entryName = "game.cia", dataSize = 400), prefixBudgetBytes = 0)
        assertEquals("game.cia", plain.single().name)
        assertNull(plain.single().prefix)
    }

    private fun assertZipOpenRefusesEncrypted(bytes: ByteArray) {
        val file = File.createTempFile("arc-zip-test", ".zip")
        try {
            file.writeBytes(bytes)
            openZipFileOrRefuse(file)?.let { fail("encrypted zip must refuse at open") }
            fail("encrypted zip must refuse at open")
        } catch (e: ZipScanRefusal) {
            assertEquals(ArchiveRefusal.Encrypted, e.refusal)
        } finally {
            file.delete()
        }
    }

    @Test
    fun boundedCopyStopsPastItsLimitBeforeWriting() {
        val data = ByteArray(300) { (it % 251).toByte() }
        // Past the limit: stops, and the crossing chunk is not
        // written at all.
        val out = ByteArrayOutputStream()
        try {
            runBlocking {
                ByteArrayInputStream(data).copyToCancellable(out, limitBytes = 10L)
            }
            fail("copy past its limit must stop")
        } catch (e: ZipCopyLimitExceeded) {
            assertEquals(0, out.size())
        }
        // Exactly at the limit copies whole and reports the count.
        val whole = ByteArrayOutputStream()
        val copied = runBlocking {
            ByteArrayInputStream(data).copyToCancellable(whole, limitBytes = 300L)
        }
        assertEquals(300L, copied)
        assertTrue(data.contentEquals(whole.toByteArray()))
    }

    @Test
    fun streamingExtractIsBoundedByItsLimit() {
        val bytes = zipBytesOf("game.nds" to ByteArray(300) { 7 })
        val out = ByteArrayOutputStream()
        try {
            runBlocking {
                extractZipEntry(ByteArrayInputStream(bytes), 0, out, limitBytes = 10L)
            }
            fail("streaming extract past its limit must stop")
        } catch (e: ZipCopyLimitExceeded) {
            assertEquals(0, out.size())
        }
        // Within the limit the entry copies whole; a missing index
        // reads -1, as before.
        val whole = ByteArrayOutputStream()
        assertEquals(
            300L,
            runBlocking {
                extractZipEntry(ByteArrayInputStream(bytes), 0, whole, limitBytes = 300L)
            },
        )
        assertEquals(300, whole.size())
        assertEquals(
            -1L,
            runBlocking {
                extractZipEntry(ByteArrayInputStream(bytes), 5, ByteArrayOutputStream())
            },
        )
    }

    @Test
    fun streamingExtractRefusesSkippedEntryPastTheCap() {
        // The first entry inflates past the (test) cap on its way
        // to the target second: the discard stops EntryTooLarge
        // instead of completing, and nothing reaches out.
        val target = ByteArray(7) { 9 }
        val bytes = zipBytesOf("big.bin" to ByteArray(300) { 7 }, "game.nds" to target)
        val out = ByteArrayOutputStream()
        try {
            runBlocking {
                extractZipEntry(
                    ByteArrayInputStream(bytes), 1, out, maxEntryBytes = 10L,
                )
            }
            fail("streaming discard past the cap must stop")
        } catch (e: ZipCopyLimitExceeded) {
            assertEquals(ArchiveRefusal.EntryTooLarge, e.settledRefusal)
            assertEquals(0, out.size())
        }
        // At the cap the skipped entry discards whole and the
        // target behind it copies intact.
        val whole = ByteArrayOutputStream()
        assertEquals(
            target.size.toLong(),
            runBlocking {
                extractZipEntry(
                    ByteArrayInputStream(bytes), 1, whole, maxEntryBytes = 300L,
                )
            },
        )
        assertTrue(target.contentEquals(whole.toByteArray()))
    }

    @Test
    fun extractsRefuseASameLeafNeighbourUnderTheWrongRawName() {
        // a/game.nds and b/game.nds share one sanitised leaf and
        // one size: the sanitised-name guard alone passes either
        // under the other's index, so the raw name recorded for
        // the index is what refuses the swap on both paths.
        val aBytes = ByteArray(300) { 1 }
        val bBytes = ByteArray(300) { 2 }
        val bytes = zipBytesOf("a/game.nds" to aBytes, "b/game.nds" to bBytes)
        val streamed = ByteArrayOutputStream()
        assertEquals(
            -1L,
            runBlocking {
                extractZipEntry(
                    ByteArrayInputStream(bytes), 1, streamed,
                    expectedName = "game.nds", expectedRawName = "a/game.nds",
                )
            },
        )
        assertEquals(0, streamed.size())
        val copied = ByteArrayOutputStream()
        assertEquals(
            300L,
            runBlocking {
                extractZipEntry(
                    ByteArrayInputStream(bytes), 1, copied,
                    expectedName = "game.nds", expectedRawName = "b/game.nds",
                )
            },
        )
        assertTrue(bBytes.contentEquals(copied.toByteArray()))
        val (result, seekableCopied) = extractSeekable(
            bytes, entryIndex = 1, entrySize = 300L,
            expectedRawName = "a/game.nds",
        )
        assertEquals(SeekableZipExtract.Refused(ArchiveRefusal.Unreadable), result)
        assertEquals(0, seekableCopied.size)
        val (matching, matchingCopied) = extractSeekable(
            bytes, entryIndex = 1, entrySize = 300L,
            expectedRawName = "b/game.nds",
        )
        assertEquals(SeekableZipExtract.Copied(300L), matching)
        assertTrue(bBytes.contentEquals(matchingCopied))
    }

    // --- the seekable extract over an open ZipFile: known-size
    // selection, the limit-vs-Damaged refusal split, short data ---

    private fun extractSeekable(
        bytes: ByteArray,
        entryIndex: Int,
        entrySize: Long,
        maxBytes: Long = Long.MAX_VALUE,
        expectedRawName: String? = null,
    ): Pair<SeekableZipExtract, ByteArray> {
        val file = File.createTempFile("arc-zip-extract", ".zip")
        try {
            file.writeBytes(bytes)
            ZipFile(file).use { zip ->
                val out = ByteArrayOutputStream()
                val result = runBlocking {
                    extractSeekableZipEntry(
                        zip, entryIndex, entrySize, out, maxBytes,
                        expectedRawName = expectedRawName,
                    )
                }
                return result to out.toByteArray()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun seekableExtractCopiesWholeAtTheKnownSize() {
        val data = ByteArray(300) { (it % 251).toByte() }
        val bytes = zipBytesOf("game.nds" to data)
        // Scanned size at the limit: copies whole, bytes intact.
        val (result, copied) = extractSeekable(bytes, entryIndex = 0, entrySize = 300L)
        assertEquals(SeekableZipExtract.Copied(300L), result)
        assertTrue(data.contentEquals(copied))
        // No scanned size: the central-directory size bounds it.
        val (cenResult, cenCopied) = extractSeekable(bytes, entryIndex = 0, entrySize = -1L)
        assertEquals(SeekableZipExtract.Copied(300L), cenResult)
        assertTrue(data.contentEquals(cenCopied))
    }

    @Test
    fun seekableExtractCountsEntriesSkippingDirectories() {
        // Index identity is scan order over non-directory entries,
        // the seekable scan's counting: a folder entry ahead of the
        // file does not shift its index.
        val data = ByteArray(300) { (it % 251).toByte() }
        val bytes = zipBytesOf("folder/" to ByteArray(0), "game.nds" to data)
        val (result, copied) = extractSeekable(bytes, entryIndex = 0, entrySize = -1L)
        assertEquals(SeekableZipExtract.Copied(300L), result)
        assertTrue(data.contentEquals(copied))
        // The walk counts past the first file too: index 1 is the
        // second non-directory entry, past a directory between them.
        val second = ByteArray(10) { 9 }
        val mixed = zipBytesOf(
            "folder/" to ByteArray(0),
            "game.nds" to data,
            "other/" to ByteArray(0),
            "second.nds" to second,
        )
        val (secondResult, secondCopied) = extractSeekable(mixed, entryIndex = 1, entrySize = -1L)
        assertEquals(SeekableZipExtract.Copied(10L), secondResult)
        assertTrue(second.contentEquals(secondCopied))
    }

    @Test
    fun seekableExtractRefusesDamagedWhenTheEntryOutgrowsItsSize() {
        // The scanned size is the central-directory size the scan
        // stamped on the entry: data past it disagrees with its
        // header, so the refusal is Damaged, and the crossing
        // chunk is never written.
        val bytes = zipBytesOf("game.nds" to ByteArray(300) { 7 })
        val (result, copied) = extractSeekable(bytes, entryIndex = 0, entrySize = 10L)
        assertEquals(SeekableZipExtract.Refused(ArchiveRefusal.Damaged), result)
        assertEquals(0, copied.size)
    }

    @Test
    fun seekableExtractRefusesDamagedWhenDataFallsShortOfItsSize() {
        // Known size past the data: the copy ends short, Damaged
        // (the caller deletes the partial temp it wrote into).
        val bytes = zipBytesOf("game.nds" to ByteArray(300) { 7 })
        val (result, copied) = extractSeekable(bytes, entryIndex = 0, entrySize = 400L)
        assertEquals(SeekableZipExtract.Refused(ArchiveRefusal.Damaged), result)
        assertEquals(300, copied.size)
    }

    @Test
    fun seekableExtractMissingIndexRefusesUnreadable() {
        val bytes = zipBytesOf("game.nds" to ByteArray(300) { 7 })
        val (result, _) = extractSeekable(bytes, entryIndex = 5, entrySize = -1L)
        assertEquals(SeekableZipExtract.Refused(ArchiveRefusal.Unreadable), result)
    }

    @Test
    fun boundedHeadCopiesAtMostMaxBytes() {
        // A bounded head stops at maxBytes without refusing: the
        // short copy is the head asked for, not Damaged -- on the
        // seekable and streaming paths alike, scanned size or not.
        val data = ByteArray(300) { (it % 251).toByte() }
        val bytes = zipBytesOf("game.nds" to data)
        val (result, copied) = extractSeekable(
            bytes, entryIndex = 0, entrySize = 300L, maxBytes = 10L,
        )
        assertEquals(SeekableZipExtract.Copied(10L), result)
        assertTrue(data.copyOf(10).contentEquals(copied))
        val (cenResult, cenCopied) = extractSeekable(
            bytes, entryIndex = 0, entrySize = -1L, maxBytes = 10L,
        )
        assertEquals(SeekableZipExtract.Copied(10L), cenResult)
        assertTrue(data.copyOf(10).contentEquals(cenCopied))
        // A head past the whole entry copies the entry whole.
        val (wholeResult, wholeCopied) = extractSeekable(
            bytes, entryIndex = 0, entrySize = 300L, maxBytes = 400L,
        )
        assertEquals(SeekableZipExtract.Copied(300L), wholeResult)
        assertTrue(data.contentEquals(wholeCopied))
        // Streaming: the same bounded head, no limit refusal.
        val out = ByteArrayOutputStream()
        assertEquals(
            10L,
            runBlocking {
                extractZipEntry(
                    ByteArrayInputStream(bytes), 0, out,
                    limitBytes = 300L, maxBytes = 10L,
                )
            },
        )
        assertTrue(data.copyOf(10).contentEquals(out.toByteArray()))
        // The copy loop itself: at most maxBytes, then a clean stop.
        val head = ByteArrayOutputStream()
        assertEquals(
            10L,
            runBlocking {
                ByteArrayInputStream(data).copyToCancellable(
                    head, limitBytes = 300L, maxBytes = 10L,
                )
            },
        )
        assertTrue(data.copyOf(10).contentEquals(head.toByteArray()))
    }

    // --- the capped staging copy loop over streams ---

    // An input that hands out at most maxPerRead bytes per call, so
    // a multi-chunk copy's crossing chunk is observable.
    private class ChunkedInputStream(
        data: ByteArray,
        private val maxPerRead: Int,
    ) : InputStream() {
        private val delegate = ByteArrayInputStream(data)

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            delegate.read(b, off, minOf(len, maxPerRead))
    }

    private class FailingOutputStream(private val failure: IOException) : OutputStream() {
        override fun write(b: Int) {
            throw failure
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            throw failure
        }
    }

    @Test
    fun stagingCopyCopiesWholeAtTheCap() {
        val data = ByteArray(300) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val copied = runBlocking {
            copyArchiveStage(ChunkedInputStream(data, 100), out, capBytes = 300L)
        }
        assertEquals(300L, copied)
        assertTrue(data.contentEquals(out.toByteArray()))
    }

    @Test
    fun stagingCopyRefusesPastTheCapWithoutWritingTheCrossingChunk() {
        // 100-byte chunks under a 250 cap: two chunks land, the
        // third would cross it and is refused unwritten.
        val data = ByteArray(300) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        try {
            runBlocking {
                copyArchiveStage(ChunkedInputStream(data, 100), out, capBytes = 250L)
            }
            fail("staging copy past its cap must stop")
        } catch (e: ArchiveStageCapExceeded) {
            assertEquals(200, out.size())
        }
    }

    @Test
    fun stagingCopyMapsAFullVolumeWriteToTheCapStop() {
        // A write failing ENOSPC (the volume shrank after the cap
        // was measured) stops the same way the cap does; any other
        // write failure propagates as itself.
        val data = ByteArray(300)
        try {
            runBlocking {
                copyArchiveStage(
                    ByteArrayInputStream(data),
                    FailingOutputStream(IOException("write failed: ENOSPC")),
                    capBytes = Long.MAX_VALUE,
                )
            }
            fail("ENOSPC staging write must stop as cap-exceeded")
        } catch (e: ArchiveStageCapExceeded) {
            // The refusal the caller reports for it: NotEnoughSpace.
        }
        try {
            runBlocking {
                copyArchiveStage(
                    ByteArrayInputStream(data),
                    FailingOutputStream(IOException("boom")),
                    capBytes = Long.MAX_VALUE,
                )
            }
            fail("generic staging write failure must propagate")
        } catch (e: IOException) {
            assertEquals("boom", e.message)
        }
    }

    // --- StagedArchiveSession: close racing a stage, duplicate
    // stages, memoized refusals, read-after-close ---

    private fun stageTempFile(bytes: Int): File =
        File.createTempFile("arc-stage-test", ".stage").apply {
            writeBytes(ByteArray(bytes) { 1 })
        }

    @Test
    fun sessionCloseDuringStageDeletesTheLateStageAndRefuses() {
        val session = StagedArchiveSession()
        val stagedFile = stageTempFile(300)
        try {
            runBlocking {
                val entered = CountDownLatch(1)
                val gate = CompletableDeferred<Unit>()
                val pending = async(Dispatchers.Default) {
                    session.stageForKey("archive") {
                        entered.countDown()
                        gate.await()
                        ArchiveStaging.Staged(stagedFile)
                    }
                }
                // The copy is in flight (outside any lock) when
                // close() runs: its snapshot cannot hold the late
                // file, so the late stage must delete its own.
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                session.close()
                gate.complete(Unit)
                assertEquals(
                    ArchiveStaging.Refused(ArchiveRefusal.Unreadable),
                    pending.await(),
                )
                assertFalse("late stage file must be deleted", stagedFile.exists())
                assertEquals(0L, session.stagedBytesForKey("archive"))
                assertTrue(session.stagedFiles().isEmpty())
            }
        } finally {
            stagedFile.delete()
        }
    }

    @Test
    fun sessionStageAfterCloseRefusesWithoutCopying() {
        val session = StagedArchiveSession()
        session.close()
        var copies = 0
        val result = runBlocking {
            session.stageForKey("archive") {
                copies++
                ArchiveStaging.Staged(stageTempFile(1))
            }
        }
        assertEquals(ArchiveStaging.Refused(ArchiveRefusal.Unreadable), result)
        assertEquals(0, copies)
    }

    @Test
    fun sessionConcurrentStagesShareOneCopyAndDeleteTheLoser() {
        val session = StagedArchiveSession()
        val files = Collections.synchronizedList(mutableListOf<File>())
        try {
            runBlocking {
                val entered = CountDownLatch(2)
                val gate = CompletableDeferred<Unit>()
                val stager: suspend () -> ArchiveStaging = {
                    val file = stageTempFile(300)
                    files.add(file)
                    entered.countDown()
                    gate.await()
                    ArchiveStaging.Staged(file)
                }
                val first = async(Dispatchers.Default) { session.stageForKey("archive", stager) }
                val second = async(Dispatchers.Default) { session.stageForKey("archive", stager) }
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                gate.complete(Unit)
                val firstResult = first.await()
                val secondResult = second.await()
                // Both callers read the one installed winner; the
                // loser's duplicate copy is deleted.
                assertEquals(firstResult, secondResult)
                val winner = (firstResult as ArchiveStaging.Staged).file
                assertTrue(winner.exists())
                assertEquals(2, files.size)
                assertEquals(1, files.count { it.exists() })
                assertEquals(300L, session.stagedBytesForKey("archive"))
                session.close()
                assertFalse(winner.exists())
            }
        } finally {
            files.forEach { it.delete() }
        }
    }

    @Test
    fun sessionMemoizesAStageRefusalPerUri() {
        val session = StagedArchiveSession()
        val copies = AtomicInteger(0)
        val stager: suspend () -> ArchiveStaging = {
            copies.incrementAndGet()
            ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace)
        }
        val first = runBlocking { session.stageForKey("archive", stager) }
        val second = runBlocking { session.stageForKey("archive", stager) }
        assertEquals(ArchiveStaging.Refused(ArchiveRefusal.NotEnoughSpace), first)
        assertEquals(first, second)
        // A dozen entries never re-copy (or re-refuse) the archive.
        assertEquals(1, copies.get())
        assertEquals(0L, session.stagedBytesForKey("archive"))
    }

    @Test
    fun sessionCloseDeletesTheStageAndStaysClosed() {
        val session = StagedArchiveSession()
        val stagedFile = stageTempFile(300)
        try {
            val staged = runBlocking {
                session.stageForKey("archive") { ArchiveStaging.Staged(stagedFile) }
            }
            assertEquals(ArchiveStaging.Staged(stagedFile), staged)
            assertEquals(300L, session.stagedBytesForKey("archive"))
            assertEquals(setOf(stagedFile), session.stagedFiles())
            session.close()
            assertFalse(stagedFile.exists())
            assertEquals(0L, session.stagedBytesForKey("archive"))
            // Idempotent: the pick's later close is a no-op.
            session.close()
        } finally {
            stagedFile.delete()
        }
    }

    @Test
    fun sessionStagedBytesAreRecordedAtInstall() {
        // The length is recorded once when the stage installs (the
        // staged file never changes size): later reads return the
        // recording, not a fresh stat of the file.
        val session = StagedArchiveSession()
        val stagedFile = stageTempFile(300)
        try {
            runBlocking {
                session.stageForKey("archive") { ArchiveStaging.Staged(stagedFile) }
            }
            assertEquals(300L, session.stagedBytesForKey("archive"))
            stagedFile.writeBytes(ByteArray(10) { 1 })
            assertEquals(10L, stagedFile.length())
            assertEquals(300L, session.stagedBytesForKey("archive"))
            session.close()
            assertEquals(0L, session.stagedBytesForKey("archive"))
        } finally {
            stagedFile.delete()
        }
    }

    private fun patchZipEncryptionFlag(bytes: ByteArray) {
        fun u16(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
        }
        fun u16At(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        // Local header: general-purpose flag at offset 6, bit 0 set.
        u16(6, u16At(6) or 0x0001)
        // Central directory header (PK\x01\x02): flag at offset 8.
        var i = 0
        while (i + 4 <= bytes.size) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() &&
                bytes[i + 2] == 0x01.toByte() && bytes[i + 3] == 0x02.toByte()
            ) {
                u16(i + 8, u16At(i + 8) or 0x0001)
                return
            }
            i++
        }
        fail("central directory not found")
    }

    private fun patchZipMethod(bytes: ByteArray, method: Int) {
        fun u16(offset: Int, value: Int) {
            bytes[offset] = value.toByte()
            bytes[offset + 1] = (value ushr 8).toByte()
        }
        // Local header: method at offset 8.
        u16(8, method)
        // Central directory header (PK\x01\x02): method at offset 10.
        var i = 0
        while (i + 4 <= bytes.size) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() &&
                bytes[i + 2] == 0x01.toByte() && bytes[i + 3] == 0x02.toByte()
            ) {
                u16(i + 10, method)
                return
            }
            i++
        }
        fail("central directory not found")
    }
}
