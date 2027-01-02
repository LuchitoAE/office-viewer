package dev.aquino.officeviewer

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** Cambios sobre un documento abierto, que se guardan en una copia y nunca en el original. */
interface CopySession {
    val unsaved: Boolean
    var saving: Boolean

    /** Cambia, por identidad, con cada edición. */
    val revision: Any

    /** La copia en la que se guarda, una vez elegida. */
    var copy: Uri?
}

@Composable
fun SaveButton(session: CopySession, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = session.unsaved && !session.saving) {
        Text(stringResource(if (session.copy == null) R.string.save_copy else R.string.save))
    }
}

/** Nombre propuesto para la copia de [name]. */
fun copyName(name: String, suffix: String, extension: String): String {
    val base = if (name.endsWith(extension, ignoreCase = true)) name.dropLast(extension.length) else name
    return "${base.removeSuffix(" $suffix")} $suffix$extension"
}
