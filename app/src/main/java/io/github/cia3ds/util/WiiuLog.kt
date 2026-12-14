package io.github.cia3ds.util

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.github.cia3ds.R

enum class WiiuInputKind {
    Wud,
    Wux,
    Wua,
    NusFolder,
    InstalledFolder,
}

fun wiiuInputKindText(ctx: Context, kind: WiiuInputKind): String = when (kind) {
    WiiuInputKind.Wud -> ctx.getString(R.string.wiiu_log_kind_wud)
    WiiuInputKind.Wux -> ctx.getString(R.string.wiiu_log_kind_wux)
    WiiuInputKind.Wua -> ctx.getString(R.string.wiiu_log_kind_wua)
    WiiuInputKind.NusFolder -> ctx.getString(R.string.wiiu_log_kind_nus)
    WiiuInputKind.InstalledFolder -> ctx.getString(R.string.wiiu_log_kind_installed)
}

fun wiiuInputKindForName(name: String): WiiuInputKind {
    val lower = name.lowercase()
    return when {
        lower.endsWith(".wux") -> WiiuInputKind.Wux
        lower.endsWith(".wua") -> WiiuInputKind.Wua
        else -> WiiuInputKind.Wud
    }
}

fun wiiuInputLine(ctx: Context, name: String, kind: WiiuInputKind): String =
    ctx.getString(R.string.wiiu_log_input, name, wiiuInputKindText(ctx, kind))

fun wiiuOutputName(ctx: Context, uri: Uri, fallback: String?): String {
    val queried = runCatching {
        ctx.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    val fromUri = queried
        ?: runCatching { DocumentFile.fromSingleUri(ctx, uri)?.name }.getOrNull()
        ?: uri.lastPathSegment?.substringAfterLast('/')
    val cleaned = fromUri?.removeSuffix(".part")?.takeIf { it.isNotBlank() }
    return cleaned ?: fallback.orEmpty()
}

fun wiiuInputLineMulti(
    ctx: Context,
    parts: List<Pair<String, WiiuInputKind>>,
): String {
    val names = parts.joinToString(" + ") { it.first }
    val kinds = parts.joinToString(", ") { wiiuInputKindText(ctx, it.second) }
    return ctx.getString(R.string.wiiu_log_input, names, kinds)
}
