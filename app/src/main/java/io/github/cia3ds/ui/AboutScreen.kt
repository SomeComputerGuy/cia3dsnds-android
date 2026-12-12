package io.github.cia3ds.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.cia3ds.BuildConfig
import io.github.cia3ds.R
import io.github.cia3ds.jni.Cia3ds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AboutScreen() {
    val ctx = LocalContext.current
    val engineVersion = Cia3ds.version()
    var fullLicenseShown by rememberSaveable { mutableStateOf(false) }
    // The full texts are generated assets (see app/build.gradle.kts:
    // COPYING and LICENSE from the repo root, the archive libraries'
    // LICENSE-* assets beside them), read off the composition thread
    // only while the section is shown. A null text after loading
    // means the asset could not be read; the section then shows a
    // fallback instead of silently omitting it. The one licenses
    // list below drives both this load and the boxes.
    val licenseTexts = produceState<List<String?>?>(null, fullLicenseShown) {
        if (!fullLicenseShown) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            // Trimmed here, once, when the load lands -- never in
            // composition, where every recomposition would re-trim
            // the full COPYING text on the main thread.
            licenseAssets.map { (_, asset) -> readLicenseAsset(ctx, asset)?.trim() }
        }
    }
    val scroll = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    painter = painterResource(R.drawable.app_logo),
                    contentDescription = null,
                    modifier = Modifier.size(144.dp).clip(RoundedCornerShape(28.dp)),
                )
                Spacer(Modifier.width(20.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "${stringResource(R.string.about_engine_label)}: $engineVersion",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    stringResource(R.string.about_blurb),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_license_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_license_summary),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { fullLicenseShown = !fullLicenseShown }) {
                    Text(
                        if (fullLicenseShown)
                            stringResource(R.string.about_license_hide)
                        else
                            stringResource(R.string.about_license_show)
                    )
                }
                if (fullLicenseShown) {
                    // Null list: still loading. Loaded list with a null
                    // entry: that asset could not be read.
                    val texts = licenseTexts.value
                    val loadFailed = stringResource(R.string.about_license_load_failed)
                    // Each license gets its own height-capped
                    // scrolling box (see LicenseBox): the full texts
                    // are tens of KB, and in the page's own scroll
                    // column they would stretch the page by their
                    // full height and lose the reader's place. Only
                    // the capped viewport is shown at once.
                    licenseAssets.zip(texts ?: List(licenseAssets.size) { null }).forEach { (license, text) ->
                        key(license.first) {
                            LicenseBox(
                                labelRes = license.first,
                                text = if (texts == null) "" else text ?: loadFailed,
                            )
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_contributors_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_contributors),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.about_license_third_party_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.about_attribution),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.about_license_third_party),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

// Every licence text shown in the expanded section, as (label,
// asset name) pairs in display order: the app's own GPL and MIT
// texts first, then the vendored third-party texts compiled into
// libcia3ds.so (generated assets, see app/build.gradle.kts).
// mbedTLS's full Apache text is shown below; ndstool's and libblz's
// GPL text is the COPYING shown above. The archive decoder libraries
// (libarchive, liblzma, zstd, bzip2) ride this same list: their
// LICENSE-* assets are generated beside the Project_CTR ones, and
// the file-icon-vectors MIT text (the archive tile icons) with them,
// and microtar's MIT text (LICENSE-microtar, a plain asset: the
// bundle tar core ports microtar functions rather than vendoring
// the library, so there is no vendored file to generate it from).
// The one list drives both the asset load and the boxes, so adding a
// licence is adding one line here.
private val licenseAssets = listOf(
    R.string.about_license_gpl to "COPYING",
    R.string.about_license_mit to "LICENSE",
    R.string.about_license_project_ctr to "Project_CTR-LICENSE",
    R.string.about_license_libyaml to "libyaml-LICENSE",
    R.string.about_license_libfmt to "libfmt-LICENSE",
    R.string.about_license_libtoolchain to "libtoolchain-LICENSE",
    R.string.about_license_libnintendo_n3ds to "libnintendo-n3ds-LICENSE",
    R.string.about_license_libbroadon_es to "libbroadon-es-LICENSE",
    R.string.about_license_mbedtls to "mbedTLS-APACHE-2.0",
    R.string.about_license_libarchive to "LICENSE-libarchive",
    R.string.about_license_liblzma to "LICENSE-xz",
    R.string.about_license_zstd to "LICENSE-zstd",
    R.string.about_license_bzip2 to "LICENSE-bzip2",
    R.string.about_license_file_icons to "LICENSE-file-icons",
    R.string.about_license_microtar to "LICENSE-microtar",
)

// One license's label and its height-capped scrolling box. The
// scroll state is rememberScrollState(), like the page's own, so
// each box keeps its place across configuration changes.
@Composable
private fun LicenseBox(labelRes: Int, text: String) {
    val scroll = rememberScrollState()
    Text(
        stringResource(labelRes),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
            .verticalScroll(scroll),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

// Null when the asset cannot be read, so the caller can say so instead
// of showing nothing. Call off the main thread.
private fun readLicenseAsset(ctx: Context, name: String): String? =
    runCatching {
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()
