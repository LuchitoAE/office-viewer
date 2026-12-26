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
import dev.aquino.officeviewer.docx.Docx
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.xlsx.Workbook
import dev.aquino.officeviewer.xlsx.XlsxReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val OLE_SIGNATURE = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())

/**
 * Con Android 11 y la extensión 13 de S, o superior, `androidx.pdf` usa el motor moderno, que
 * permite buscar texto y abrir PDF con contraseña. Por debajo usa el `PdfRenderer` clásico.
 */
val modernPdfRenderer: Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

sealed interface OpenDocument : AutoCloseable {
    class Pdf(val pdf: PdfDocument) : OpenDocument {
        override fun close() = pdf.close()
    }

    class Word(val content: WordContent) : OpenDocument {
        override fun close() = Unit
    }

    class Excel(val workbook: Workbook) : OpenDocument {
        override fun close() = Unit
    }
}

private class UnsupportedFileException(@param:StringRes val reason: Int) : Exception()

sealed interface ViewerState {
    data object Empty : ViewerState
    data object Loading : ViewerState
    data class NeedsPassword(val uri: Uri, val wrongPassword: Boolean) : ViewerState
    data class Ready(val document: OpenDocument, val uri: Uri, val name: String) : ViewerState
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
                val type = typeOf(uri, name)
                val document = when (type) {
                    DocumentType.PDF -> OpenDocument.Pdf(loader.openDocument(uri, password))
                    DocumentType.WORD -> OpenDocument.Word(readFile(uri) { WordContent(Docx.read(it)) })
                    DocumentType.EXCEL -> OpenDocument.Excel(readFile(uri) { XlsxReader.read(it) })
                }
                replaceState(ViewerState.Ready(document, uri, name))
                val key = uri.toString()
                if (store.keepAccess(key)) updateRecents(recents.withOpened(key, name, type))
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
            } catch (e: UnsupportedFileException) {
                replaceState(ViewerState.Failed(e.reason))
            } catch (e: Exception) {
                // El proveedor de archivos y el servicio PDF pueden fallar con tipos muy distintos.
                Log.w("ViewerViewModel", "No se pudo abrir el documento", e)
                replaceState(ViewerState.Failed(R.string.open_error))
            } catch (e: VirtualMachineError) {
                // Sin memoria, o XML con un anidamiento extremo.
                Log.w("ViewerViewModel", "Documento demasiado grande o complejo", e)
                replaceState(ViewerState.Failed(R.string.too_large))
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

    private suspend fun typeOf(uri: Uri, name: String): DocumentType = withContext(Dispatchers.IO) {
        val mime = getApplication<Application>().contentResolver.getType(uri)
        DocumentType.entries.find { it.mime == mime }
            ?: DocumentType.entries.find { name.endsWith(it.extension, ignoreCase = true) }
            ?: sniffType(uri)
    }

    /** Algunas apps entregan el archivo sin tipo ni nombre: se mira el contenido. */
    private fun sniffType(uri: Uri): DocumentType {
        val input = getApplication<Application>().contentResolver.openInputStream(uri) ?: return DocumentType.PDF
        return input.buffered().use { source ->
            source.mark(OLE_SIGNATURE.size)
            if (source.readNBytesCompat(OLE_SIGNATURE.size).contentEquals(OLE_SIGNATURE)) {
                throw UnsupportedFileException(R.string.office_protected)
            }
            source.reset()
            // Lo que no es un ZIP no tiene entradas.
            val parts = ZipInputStream(source)
            generateSequence { parts.nextEntry }.firstNotNullOfOrNull {
                when (it.name.substringBefore('/')) {
                    "word" -> DocumentType.WORD
                    "xl" -> DocumentType.EXCEL
                    else -> null
                }
            } ?: DocumentType.PDF
        }
    }

    /** Los formatos de Office son ZIP y hacen falta en un archivo local para leer sus partes. */
    private suspend fun <T> readFile(uri: Uri, read: (File) -> T): T = withContext(Dispatchers.IO) {
        val application = getApplication<Application>()
        val copy = File.createTempFile("office", null, application.cacheDir)
        try {
            val input = application.contentResolver.openInputStream(uri) ?: throw IOException("Sin contenido")
            input.use { source -> copy.outputStream().use { source.copyTo(it) } }
            // Los archivos con contraseña y los antiguos (.doc, .xls) no son ZIP sino contenedores OLE.
            val start = copy.inputStream().use { it.readNBytesCompat(OLE_SIGNATURE.size) }
            if (start.contentEquals(OLE_SIGNATURE)) throw UnsupportedFileException(R.string.office_protected)
            read(copy)
        } finally {
            copy.delete()
        }
    }

    private fun InputStream.readNBytesCompat(count: Int): ByteArray {
        val bytes = ByteArray(count)
        val read = read(bytes)
        return bytes.copyOf(read.coerceAtLeast(0))
    }

    private suspend fun displayName(uri: Uri): String = withContext(Dispatchers.IO) {
        getApplication<Application>().contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: getApplication<Application>().getString(R.string.unnamed)
    }
}
