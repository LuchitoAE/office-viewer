package dev.aquino.officeviewer

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Con Android 11 y la extensión 13 de S, o superior, `androidx.pdf` usa el motor moderno, que
 * permite buscar texto y abrir PDF con contraseña. Por debajo usa el `PdfRenderer` clásico.
 */
val modernPdfRenderer: Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

sealed interface ViewerState {
    data object Empty : ViewerState
    data object Loading : ViewerState
    data class NeedsPassword(val uri: Uri, val wrongPassword: Boolean) : ViewerState
    data class Ready(val document: PdfDocument, val uri: Uri, val name: String) : ViewerState
    data class Failed(@param:StringRes val message: Int) : ViewerState
}

class ViewerViewModel(application: Application) : AndroidViewModel(application) {
    // El PdfRenderer clásico solo admite una página abierta a la vez. androidx.pdf 1.0.0-beta01 le
    // hace peticiones en paralelo y, si chocan, da a la página un tamaño falso de 400x400.
    private val loader = SandboxedPdfLoader(
        application,
        if (modernPdfRenderer) Dispatchers.IO else Dispatchers.IO.limitedParallelism(1),
    )
    private val store = RecentsStore(application)
    private var loadJob: Job? = null

    var recents by mutableStateOf(store.load())
        private set

    var state by mutableStateOf<ViewerState>(ViewerState.Empty)
        private set

    fun open(uri: Uri, password: String? = null) {
        loadJob?.cancel()
        replaceState(ViewerState.Loading)
        loadJob = viewModelScope.launch {
            try {
                val name = displayName(uri)
                val document = loader.openDocument(uri, password)
                replaceState(ViewerState.Ready(document, uri, name))
                val key = uri.toString()
                if (store.keepAccess(key)) updateRecents(recents.withOpened(key, name))
            } catch (e: CancellationException) {
                throw e
            } catch (_: PdfPasswordException) {
                replaceState(
                    if (modernPdfRenderer) {
                        ViewerState.NeedsPassword(uri, wrongPassword = password != null)
                    } else {
                        // El PdfRenderer clásico no admite contraseñas.
                        ViewerState.Failed(R.string.password_unsupported)
                    },
                )
            } catch (e: Exception) {
                // El proveedor de archivos y el servicio PDF pueden fallar con tipos muy distintos.
                Log.w("ViewerViewModel", "No se pudo abrir el PDF", e)
                replaceState(ViewerState.Failed(R.string.open_error))
            }
        }
    }

    fun close() {
        loadJob?.cancel()
        replaceState(ViewerState.Empty)
    }

    fun lastPosition(uri: Uri): ReadingPosition? =
        recents.find { it.uri == uri.toString() }?.position

    fun savePosition(uri: Uri, position: ReadingPosition) =
        updateRecents(recents.withPosition(uri.toString(), position))

    fun forget(recent: Recent) = updateRecents(recents - recent)

    private fun updateRecents(new: List<Recent>) {
        val kept = new.mapTo(HashSet()) { it.uri }
        recents.filter { it.uri !in kept }.forEach { store.releaseAccess(it.uri) }
        recents = new
        store.save(new)
    }

    override fun onCleared() {
        (state as? ViewerState.Ready)?.document?.close()
    }

    private fun replaceState(new: ViewerState) {
        val previous = state
        state = new
        (previous as? ViewerState.Ready)?.document?.close()
    }

    private suspend fun displayName(uri: Uri): String = withContext(Dispatchers.IO) {
        getApplication<Application>().contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: "PDF"
    }
}
