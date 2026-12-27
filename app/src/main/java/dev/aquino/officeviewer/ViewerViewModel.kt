package dev.aquino.officeviewer

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import dev.aquino.officeviewer.docx.Docx
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.pdf.liftMarks
import dev.aquino.officeviewer.pdf.writeMarks
import dev.aquino.officeviewer.pptx.Deck
import dev.aquino.officeviewer.pptx.readPptx
import dev.aquino.officeviewer.xlsx.Recalculator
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
    val unsaved: Boolean get() = false

    /** [base] es el archivo sin nuestras marcas, si las traía; entonces es lo que muestra [pdf]. */
    class Pdf(
        val pdf: PdfDocument,
        val source: Uri,
        val password: String?,
        val base: File?,
        val marks: PdfMarks,
    ) : OpenDocument {
        override val unsaved get() = marks.unsaved
        override fun close() {
            pdf.close()
            base?.delete()
        }
    }

    class Word(val session: WordSession) : OpenDocument {
        override val unsaved get() = session.unsaved
        override fun close() = Unit
    }

    class Excel(val session: ExcelSession) : OpenDocument {
        override val unsaved get() = session.unsaved
        override fun close() = session.close()
    }

    class PowerPoint(val deck: Deck) : OpenDocument {
        override fun close() = deck.close()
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

    init {
        // Restos de documentos que quedaron si Android cerró la app con uno abierto.
        viewModelScope.launch(Dispatchers.IO) {
            val yesterday = System.currentTimeMillis() - 24 * 60 * 60 * 1000
            application.cacheDir.listFiles { file -> file.isFile && file.lastModified() < yesterday }
                ?.forEach { it.delete() }
        }
    }

    var recents by mutableStateOf(store.load())
        private set

    var state by mutableStateOf<ViewerState>(ViewerState.Empty)
        private set

    /** Lo que se iba a hacer, a la espera de confirmar que se descartan los cambios sin guardar. */
    var pendingExit by mutableStateOf<(() -> Unit)?>(null)
        private set

    private fun unlessUnsaved(action: () -> Unit) {
        if ((state as? ViewerState.Ready)?.document?.unsaved == true) pendingExit = action else action()
    }

    fun discardChanges() {
        pendingExit?.invoke()
        pendingExit = null
    }

    fun keepEditing() {
        pendingExit = null
    }

    fun open(uri: Uri, password: String? = null) = unlessUnsaved { load(uri, password) }

    private fun load(uri: Uri, password: String?) {
        loadJob?.cancel()
        replaceState(ViewerState.Loading)
        loadJob = viewModelScope.launch {
            try {
                val name = displayName(uri)
                val type = typeOf(uri, name)
                val document = when (type) {
                    DocumentType.PDF -> openPdf(uri, password)
                    DocumentType.WORD -> OpenDocument.Word(WordSession(readFile(uri) { WordContent(Docx.read(it)) }))
                    DocumentType.EXCEL -> openExcel(uri)
                    DocumentType.POWERPOINT -> openPowerPoint(uri)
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

    private suspend fun openPdf(uri: Uri, password: String?): OpenDocument.Pdf {
        val base = withContext(Dispatchers.IO) { File.createTempFile("base", ".pdf", getApplication<Application>().cacheDir) }
        var opened = false
        try {
            val marks = try {
                readFile(uri) { liftMarks(it, password, base) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Se podrá leer igual, con las marcas fijas; si falta la contraseña, lo dirá el visor.
                Log.w("ViewerViewModel", "No se pudieron recuperar las marcas", e)
                null
            }
            val pdf = loader.openDocument(if (marks == null) uri else base.toUri(), password)
            opened = marks != null
            return OpenDocument.Pdf(pdf, uri, password, base.takeIf { opened }, PdfMarks(marks.orEmpty()))
        } finally {
            if (!opened) base.delete()
        }
    }

    private suspend fun openExcel(uri: Uri): OpenDocument.Excel {
        val source = withContext(Dispatchers.IO) { File.createTempFile("book", null, getApplication<Application>().cacheDir) }
        var opened = false
        try {
            val workbook = readFile(uri) {
                it.copyTo(source, overwrite = true)
                XlsxReader.read(it)
            }
            // Los libros que no vienen de Excel pueden traer las fórmulas sin su resultado.
            val completed = withContext(Dispatchers.Default) {
                if (workbook.hasPending) Recalculator(workbook).complete(workbook) else emptyMap()
            }
            return OpenDocument.Excel(ExcelSession(workbook, source, viewModelScope, completed = completed)).also { opened = true }
        } finally {
            if (!opened) source.delete()
        }
    }

    /** Las imágenes se leen del archivo según se ven, así que hay que conservarlo. */
    private suspend fun openPowerPoint(uri: Uri): OpenDocument.PowerPoint {
        val source = withContext(Dispatchers.IO) { File.createTempFile("deck", null, getApplication<Application>().cacheDir) }
        var opened = false
        try {
            val deck = readFile(uri) {
                it.copyTo(source, overwrite = true)
                readPptx(source)
            }
            return OpenDocument.PowerPoint(deck).also { opened = true }
        } finally {
            if (!opened) source.delete()
        }
    }

    fun close() = unlessUnsaved {
        loadJob?.cancel()
        replaceState(ViewerState.Empty)
    }

    fun saveWord(document: OpenDocument.Word, uri: Uri) =
        saveCopy(document, document.session, DocumentType.WORD, uri) { file ->
            val (bytes, body) = document.session.write()
            file.writeBytes(bytes);
            { document.session.onSaved(body) }
        }

    /** Lo que esté a medio escribir en una celda se da por bueno antes de guardar. */
    fun saveExcel(document: OpenDocument.Excel, uri: Uri) = document.session.commit {
        saveCopy(document, document.session, DocumentType.EXCEL, uri) { file ->
            document.session.write(file);
            { document.session.onSaved() }
        }
    }

    fun savePdf(document: OpenDocument.Pdf, uri: Uri) {
        // Se vuelve a leer en cada guardado, así que no puede machacarse.
        if (document.base == null && uri == document.source) return toast(R.string.save_over_original)
        val marks = document.marks.marks
        saveCopy(document, document.marks, DocumentType.PDF, uri) { file ->
            readFile(document.base?.toUri() ?: document.source) { writeMarks(it, document.password, marks, file) }
            loader.openDocument(file.toUri(), document.password).use {
                if (it.pageCount != document.pdf.pageCount) throw IOException("La copia no se abre bien")
            };
            { document.marks.onSaved(marks) }
        }
    }

    /**
     * Guarda en [uri], que nunca es el original, y sigue sobre esa copia. [write] prepara el archivo
     * fuera del hilo principal y devuelve lo que hay que hacer cuando ya está entregado.
     */
    private fun saveCopy(
        document: OpenDocument,
        session: CopySession,
        type: DocumentType,
        uri: Uri,
        write: suspend (File) -> (() -> Unit),
    ) {
        if (session.saving) return
        session.saving = true
        viewModelScope.launch {
            try {
                val onSaved = withContext(Dispatchers.IO) {
                    val application = getApplication<Application>()
                    val ready = File.createTempFile("copy", null, application.cacheDir)
                    try {
                        write(ready).also {
                            val output = application.contentResolver.openOutputStream(uri, "wt")
                                ?: throw IOException("No se puede escribir")
                            output.use { target -> ready.inputStream().use { it.copyTo(target) } }
                        }
                    } finally {
                        ready.delete()
                    }
                }
                onSaved()
                session.copy = uri
                toast(R.string.saved)
                if ((state as? ViewerState.Ready)?.document === document) {
                    val name = displayName(uri)
                    replaceState(ViewerState.Ready(document, uri, name))
                    val key = uri.toString()
                    if (store.keepAccess(key)) updateRecents(recents.withOpened(key, name, type))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ViewerViewModel", "No se pudo guardar", e)
                toast(R.string.save_error)
            } catch (e: VirtualMachineError) {
                Log.w("ViewerViewModel", "Sin memoria para guardar", e)
                toast(R.string.save_error)
            } finally {
                session.saving = false
            }
        }
    }

    private fun toast(@StringRes message: Int) =
        Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()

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
                    "ppt" -> DocumentType.POWERPOINT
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
            // Los archivos con contraseña y los antiguos (.doc, .xls, .ppt) no son ZIP sino contenedores OLE.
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
