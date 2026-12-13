package io.github.cia3ds.prefs

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.cia3ds.jni.NdsOutputFormat
import io.github.cia3ds.jni.OutputFormat
import io.github.cia3ds.jni.WiiuOp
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

fun applyTemplate(template: String, name: String, format: OutputFormat): String =
    applyTemplate(template, name, format.extension, format.extension)

fun applyTemplate(template: String, name: String, format: NdsOutputFormat): String =
    applyTemplate(template, name, format.token(), format.extension)

fun applyTemplate(template: String, name: String, op: WiiuOp): String =
    applyTemplate(template, name, op.extension, op.extension)

private fun applyTemplate(template: String, name: String, token: String, extension: String): String {
    val raw = template.takeIf { it.isNotBlank() } ?: DEFAULT_OUTPUT_TEMPLATE
    var body = raw
        .replace("{name}", name)
        .replace("{format}", token)
        .filter { it.code >= 0x20 && it.code != 0x7F && it !in "/\\:*?\"<>|" }
    val trailingToken = ".$token"
    val trailingExtension = ".$extension"
    when {
        body.endsWith(trailingToken, ignoreCase = true) ->
            body = body.dropLast(trailingToken.length)
        body.endsWith(trailingExtension, ignoreCase = true) ->
            body = body.dropLast(trailingExtension.length)
    }
    val extBytes = ".$extension".toByteArray(Charsets.UTF_8).size
    val usable = if (body.isBlank() || body == "." || body == "..") {
        "decrypted"
    } else {
        body
    }
    return "${usable.takeUtf8Bytes((255 - extBytes).coerceAtLeast(0))}.$extension"
}

@Composable
fun rememberOutputTemplateState(): MutableState<String> {
    val ctx = LocalContext.current
    return remember { mutableStateOf(loadOutputTemplate(ctx)) }
}
