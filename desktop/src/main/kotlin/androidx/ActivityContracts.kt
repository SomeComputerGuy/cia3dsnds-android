package androidx.activity.result.contract

import android.net.Uri
import android.util.Log
import android.widget.Toast
import io.github.cia3ds.desktop.DesktopFiles
import io.github.cia3ds.desktop.DesktopServices
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.dialogs.FileKitDialogException
import io.github.vinceglb.filekit.dialogs.FileKitMode
import io.github.vinceglb.filekit.dialogs.openDirectoryPicker
import io.github.vinceglb.filekit.dialogs.openFilePicker
import io.github.vinceglb.filekit.dialogs.openFileSaver

object ActivityResultContracts {
    interface Contract<I, O> {
        suspend fun ask(input: I): O
    }

    class OpenMultipleDocuments : Contract<Array<String>, List<Uri>> {
        override suspend fun ask(input: Array<String>): List<Uri> =
            choose { FileKit.openFilePicker(mode = FileKitMode.Multiple()) }
                .orEmpty().map { DesktopFiles.documentUri(it.file) }
    }

    class OpenDocumentTree : Contract<Uri?, Uri?> {
        override suspend fun ask(input: Uri?): Uri? =
            choose { FileKit.openDirectoryPicker() }?.let { DesktopFiles.treeUri(it.file) }
    }

    class CreateDocument(private val mime: String) : Contract<String, Uri?> {
        override suspend fun ask(input: String): Uri? {
            val extension = input.substringAfterLast('.', "")
            return choose {
                FileKit.openFileSaver(
                    suggestedName = input.removeSuffix(".$extension"),
                    defaultExtension = extension.ifEmpty { null },
                )
            }?.let { DesktopFiles.outputUri(it.file) }
        }
    }

    class RequestPermission : Contract<String, Boolean> {
        override suspend fun ask(input: String): Boolean = true
    }
}

private suspend fun <T> choose(dialog: suspend () -> T?): T? = try {
    dialog()
} catch (e: FileKitDialogException) {
    Log.w("cia3ds-dialog", "file dialog closed without a choice", e)
    Toast.makeText(DesktopServices.application, "Nothing was chosen.", Toast.LENGTH_LONG).show()
    null
}
