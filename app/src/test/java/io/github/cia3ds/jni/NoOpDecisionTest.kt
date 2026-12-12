// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.jni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoOpDecisionTest {

    // --- NDS: the Trim checkbox is part of the output type ---

    private fun ndsInfo(
        secure: NdsAreaState = NdsAreaState.Decrypted,
        modcrypt: NdsAreaState = NdsAreaState.Unknown,
        family: NdsFamily = NdsFamily.Nds,
        trimAvailable: Boolean = false,
        isTwlCia: Boolean = false,
    ) = NdsInfo(
        family = family,
        secure = secure,
        modcrypt = modcrypt,
        trimAvailable = trimAvailable,
        isTwlCia = isTwlCia,
    )

    private fun ndsNoOp(
        info: NdsInfo,
        inputName: String,
        format: NdsOutputFormat = NdsOutputFormat.Nds,
    ): Boolean = alreadyDecryptedNoOp(
        NdsVerdict.Nds(info), inputName, OutputFormat.Cia, format, null,
    )

    @Test
    fun decryptedNdsSameExtensionUntrimmedSkips() {
        assertTrue(ndsNoOp(ndsInfo(), "game.nds"))
        assertTrue(ndsNoOp(ndsInfo(), "GAME.NDS"))
    }

    @Test
    fun decryptedNdsTrimOnSkipsOnlyWhenTrimCannotTrim() {
        // Trim is part of the output type: a trim that can
        // actually trim is a conversion, not a skip.
        assertFalse(
            ndsNoOp(ndsInfo(trimAvailable = true), "game.nds", NdsOutputFormat.NdsTrimmed)
        )
        assertTrue(
            ndsNoOp(ndsInfo(trimAvailable = false), "game.nds", NdsOutputFormat.NdsTrimmed)
        )
    }

    @Test
    fun decryptedNdsExtensionChangeConverts() {
        assertFalse(ndsNoOp(ndsInfo(), "game.nds", NdsOutputFormat.Dsi))
        assertFalse(ndsNoOp(ndsInfo(), "game.srl", NdsOutputFormat.Nds))
    }

    @Test
    fun encryptedUnknownAndHomebrewNdsNeverSkip() {
        assertFalse(ndsNoOp(ndsInfo(secure = NdsAreaState.Encrypted), "game.nds"))
        assertFalse(ndsNoOp(ndsInfo(secure = NdsAreaState.Unknown), "game.nds"))
        // No decryptable area at all is not an already-decrypted
        // finding -- for a DSi ROM either: no secure area and no
        // modcrypt areas is treated like homebrew.
        assertFalse(
            ndsNoOp(
                ndsInfo(secure = NdsAreaState.None, modcrypt = NdsAreaState.None),
                "game.nds",
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(
                    secure = NdsAreaState.None,
                    modcrypt = NdsAreaState.None,
                    family = NdsFamily.DsiOnly,
                ),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
    }

    @Test
    fun dsiModcryptAbsentToSkipDecryptedNeedsFlagRepair() {
        val dsi = NdsFamily.DsiOnly
        // Decrypted modcrypt areas still carry header 0x1C bit1, so
        // they are not done: the modcrypt op opsFor requests for
        // that state clears the flag (and the output re-sniffs
        // modcrypt None, which does skip below).
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Decrypted),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertTrue(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.None),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        // Unknown anywhere applicable decides nothing.
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Unknown),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Encrypted),
                "game.dsi",
                NdsOutputFormat.Dsi,
            )
        )
        // A DSi ROM asked for .nds is a conversion by extension.
        assertFalse(
            ndsNoOp(
                ndsInfo(family = dsi, modcrypt = NdsAreaState.Decrypted),
                "game.dsi",
                NdsOutputFormat.Nds,
            )
        )
    }

    @Test
    fun twlCiaInputNeverSkips() {
        // The extension is the container's, not the ROM's:
        // extracting the SRL is a conversion even when the SRL
        // inside is already decrypted.
        assertFalse(ndsNoOp(ndsInfo(isTwlCia = true), "game.cia"))
        assertFalse(
            ndsNoOp(ndsInfo(isTwlCia = true), "game.cia", NdsOutputFormat.Dsi)
        )
    }

    // --- 3DS: same container after normalising .3ds/.cci ---

    private fun profile(
        isNcsd: Boolean,
        kind: TitleKind = TitleKind.Game,
        alreadyDecrypted: Boolean = true,
    ) = CiaProfile(
        kind = kind,
        alreadyDecrypted = alreadyDecrypted,
        isNcsd = isNcsd,
    )

    private fun threeDsNoOp(p: CiaProfile, format: OutputFormat): Boolean =
        alreadyDecryptedNoOp(
            NdsVerdict.NotNds, "game.cia", format, NdsOutputFormat.Nds, p,
        )

    @Test
    fun decryptedCiaToCiaSkipsOtherContainersConvert() {
        assertTrue(threeDsNoOp(profile(isNcsd = false), OutputFormat.Cia))
        assertFalse(threeDsNoOp(profile(isNcsd = false), OutputFormat.Cci))
        assertFalse(threeDsNoOp(profile(isNcsd = false), OutputFormat.ThreeDs))
    }

    @Test
    fun decryptedNonGameCiaToRebuildSkipsLikeNative() {
        // The native pipeline rebuilds a non-Game title asked
        // for CCI/3DS as a CIA (with its warning), so the
        // produced container is the input's own CIA: a skip,
        // mirroring produced_is_ncsd in cia3ds_jni.cpp.
        for (kind in listOf(
            TitleKind.Patch, TitleKind.Demo, TitleKind.System,
            TitleKind.DLC, TitleKind.Unknown,
        )) {
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.Cci),
            )
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.ThreeDs),
            )
            assertTrue(
                "kind=$kind",
                threeDsNoOp(profile(isNcsd = false, kind = kind), OutputFormat.Cia),
            )
        }
    }

    @Test
    fun decryptedNcsdTo3dsOrCciSkipsToCiaConverts() {
        // .3ds and .cci are the same NCSD container output.
        assertTrue(threeDsNoOp(profile(isNcsd = true), OutputFormat.Cci))
        assertTrue(threeDsNoOp(profile(isNcsd = true), OutputFormat.ThreeDs))
        assertFalse(threeDsNoOp(profile(isNcsd = true), OutputFormat.Cia))
        // Kind does not matter for an NCSD input.
        assertTrue(
            threeDsNoOp(
                profile(isNcsd = true, kind = TitleKind.Patch),
                OutputFormat.ThreeDs,
            )
        )
    }

    @Test
    fun cciAndThreeDsDecideIdentically() {
        // Both rebuild formats write the same NCSD image; only
        // the file name extension differs.
        for (isNcsd in listOf(false, true)) {
            for (kind in TitleKind.entries) {
                for (decrypted in listOf(false, true)) {
                    val p = profile(isNcsd, kind, decrypted)
                    assertEquals(
                        "isNcsd=$isNcsd kind=$kind decrypted=$decrypted",
                        OutputFormat.Cci.isNoOp(isNcsd, kind, decrypted),
                        OutputFormat.ThreeDs.isNoOp(isNcsd, kind, decrypted),
                    )
                }
            }
        }
    }

    @Test
    fun encrypted3dsNeverSkips() {
        assertFalse(
            threeDsNoOp(profile(false, alreadyDecrypted = false), OutputFormat.Cia)
        )
        assertFalse(
            threeDsNoOp(profile(false, alreadyDecrypted = false), OutputFormat.Cci)
        )
        assertFalse(
            threeDsNoOp(profile(true, alreadyDecrypted = false), OutputFormat.ThreeDs)
        )
        assertFalse(
            threeDsNoOp(profile(true, alreadyDecrypted = false), OutputFormat.Cia)
        )
    }

    // --- undecidable inputs run (the service sniff decides) ---

    @Test
    fun undecidableVerdictsNeverSkip() {
        val decryptedProfile = profile(isNcsd = true)
        // A prefix-settled NDS verdict carries no info.
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.Nds(), "game.nds",
                OutputFormat.Cia, NdsOutputFormat.Nds, decryptedProfile,
            )
        )
        // A 3DS verdict without a profile decides nothing.
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.NotNds, "game.cia",
                OutputFormat.Cia, NdsOutputFormat.Nds, null,
            )
        )
        assertFalse(
            alreadyDecryptedNoOp(
                NdsVerdict.Unknown, "game.cia",
                OutputFormat.Cia, NdsOutputFormat.Nds, decryptedProfile,
            )
        )
    }

    @Test
    fun ndsVerdictDecidesOverProfile() {
        // The family the sniff settled is the family that
        // decides; a stray 3DS profile must not override it.
        assertTrue(
            alreadyDecryptedNoOp(
                NdsVerdict.Nds(ndsInfo()), "game.nds",
                OutputFormat.ThreeDs, NdsOutputFormat.Nds,
                profile(isNcsd = false, alreadyDecrypted = false),
            )
        )
    }
}
