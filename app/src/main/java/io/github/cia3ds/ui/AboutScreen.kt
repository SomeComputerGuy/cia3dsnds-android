package io.github.cia3ds.ui

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
    var licenseTexts by remember { mutableStateOf<List<String?>?>(null) }
    LaunchedEffect(fullLicenseShown) {
        if (!fullLicenseShown || licenseTexts != null) return@LaunchedEffect
        licenseTexts = withContext(Dispatchers.IO) {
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
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                val headerText: @Composable (Modifier) -> Unit = { modifier ->
                    Column(
                        modifier = modifier,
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
                if (maxWidth < 360.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.app_logo),
                            contentDescription = null,
                            modifier = Modifier.size(144.dp).clip(RoundedCornerShape(28.dp)),
                        )
                        Spacer(Modifier.height(12.dp))
                        headerText(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.app_logo),
                            contentDescription = null,
                            modifier = Modifier.size(144.dp).clip(RoundedCornerShape(28.dp)),
                        )
                        Spacer(Modifier.width(20.dp))
                        headerText(Modifier.weight(1f))
                    }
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
                    val texts = licenseTexts
                    if (texts != null) {
                        val loadFailed = stringResource(R.string.about_license_load_failed)
                        licenseAssets.zip(texts).forEach { (license, text) ->
                            LicenseBox(
                                labelRes = license.first,
                                text = text ?: loadFailed,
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
    R.string.about_license_zarchive to "LICENSE-zarchive",
)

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

private fun readLicenseAsset(ctx: Context, name: String): String? =
    runCatching {
        ctx.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()
