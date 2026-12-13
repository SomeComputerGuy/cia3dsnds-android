package io.github.cia3ds.prefs

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.util.takeUtf8Bytes

const val DEFAULT_OUTPUT_TEMPLATE = "{name}-decrypted"

private const val PREFS_NAME = "cia3ds-prefs"
private const val KEY_TEMPLATE = "output_template"

private fun Context.outputPrefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

fun loadOutputTemplate(ctx: Context): String =
    ctx.outputPrefs().getString(KEY_TEMPLATE, null)?.takeIf { it.isNotBlank() }
        ?: DEFAULT_OUTPUT_TEMPLATE

fun saveOutputTemplate(ctx: Context, template: String) {
    ctx.outputPrefs().edit().putString(KEY_TEMPLATE, template).apply()
}

fun applyTemplate(
    template: String,
    name: String,
    fallbackStem: String,
    format: OutputFormat,
): String =
    applyTemplate(template, name, fallbackStem, format.extension, format.extension)

fun applyTemplate(
    template: String,
    name: String,
    fallbackStem: String,
    format: NdsOutputFormat,
): String =
    applyTemplate(template, name, fallbackStem, format.token(), format.extension)

private fun applyTemplate(
    template: String,
    name: String,
    fallbackStem: String,
    token: String,
    extension: String,
): String {
    val raw = template.takeIf { it.isNotBlank() } ?: DEFAULT_OUTPUT_TEMPLATE
    // Single pass over the template: substituted text is appended
    // verbatim and never re-scanned, so a file actually named
    // "{format}.cia" keeps its name ("{format}-decrypted.cia")
    // instead of having the "{format}" inside its name substituted
    // as if it were template.
    val body = StringBuilder(raw.length + name.length + token.length)
    var i = 0
    while (i < raw.length) {
        when {
            raw.startsWith("{name}", i) -> {
                body.append(name)
                i += "{name}".length
            }
            raw.startsWith("{format}", i) -> {
                body.append(token)
                i += "{format}".length
            }
            else -> {
                body.append(raw[i])
                i += 1
            }
        }
    }
    // The built stem is handed to SAF createFile verbatim below,
    // so it is made a safe single file name first, here at the
    // one place every output name (batch prep, single decrypt,
    // the settings example) is built: path separators, the FAT
    // set a destination SD card refuses (`:*?"<>|` -- legal in a
    // picked ext4/cloud name, so they must not ride to createFile
    // only to fail there, stranding the item and its cleanup
    // deleting the completed output under the provider's mangled
    // name), C0/DEL/C1 controls and the line-separator/bidi
    // overrides the panel escape also masks are stripped (a picked
    // display name or a typed template carrying any of them would
    // otherwise fail every output creation, or land under a
    // provider-mangled name), a blank or "." / ".." stem falls
    // back to the caller's localized fallback stem, and the stem
    // is capped so stem + "." + extension fits the 255 UTF-8 bytes
    // the entry sanitiser in util/FileNames caps at -- whole
    // characters only, beside the appended extension. The
    // trailing-extension strip runs AFTER the filter: a name
    // ending ".cia" plus a stripped control would otherwise keep
    // its extension through the strip and double-extend to
    // ".cia.cia". It runs again after the stem truncation below:
    // a cut landing right after an embedded ".cia" (247 a's +
    // ".cia" + 50 b's at the 251-byte stem cap) would otherwise
    // double-extend the same way.
    val extBytes = ".$extension".toByteArray(Charsets.UTF_8).size
    var result = body.toString()
        .filter { c ->
            c.code >= 0x20 && c.code !in 0x7F..0x9F &&
                c !in "/\\:*?\"<>|" && c.code != 0x2028 && c.code != 0x2029 &&
                c.code !in 0x202A..0x202E && c.code !in 0x2066..0x2069
        }
    val trailingToken = ".$token"
    val trailingExtension = ".$extension"
    when {
        result.endsWith(trailingToken, ignoreCase = true) ->
            result = result.dropLast(trailingToken.length)
        result.endsWith(trailingExtension, ignoreCase = true) ->
            result = result.dropLast(trailingExtension.length)
    }
    val cleaned = result
        .let { stem ->
            val usable = if (stem.isBlank() || stem == "." || stem == "..") {
                fallbackStem
            } else {
                stem
            }
            usable.takeUtf8Bytes((255 - extBytes).coerceAtLeast(0))
        }
        // The post-truncation strip (see the comment above): the
        // cut can expose a trailing token/extension the pre-cut
        // strip could not see, and the appended extension would
        // double it. Loop, for a cut landing after a doubled
        // embedded token.
        .let { stem ->
            var out = stem
            while (out.endsWith(trailingToken, ignoreCase = true) ||
                out.endsWith(trailingExtension, ignoreCase = true)
            ) {
                out = if (out.endsWith(trailingToken, ignoreCase = true)) {
                    out.dropLast(trailingToken.length)
                } else {
                    out.dropLast(trailingExtension.length)
                }
            }
            out
        }
        .let { stem ->
            if (stem.isBlank() || stem == "." || stem == "..") fallbackStem else stem
        }
    return "$cleaned.$extension"
}

@Composable
fun rememberOutputTemplateState(): MutableState<String> {
    val ctx = LocalContext.current
    return remember { mutableStateOf(loadOutputTemplate(ctx)) }
}
