package dev.aquino.officeviewer

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.SandboxedPdfLoader
import dev.aquino.officeviewer.docx.Docx
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.legacy.OldFormat
import dev.aquino.officeviewer.legacy.OldOfficeException
import dev.aquino.officeviewer.legacy.modernize
import dev.aquino.officeviewer.legacy.oldFormat
import dev.aquino.officeviewer.pdf.liftMarks
import dev.aquino.officeviewer.pdf.writeMarks
import dev.aquino.officeviewer.pptx.PptxFile
import dev.aquino.officeviewer.xlsx.Recalculator
import dev.aquino.officeviewer.xlsx.XlsxReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val OLE_SIGNATURE = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())

/**
 * Con Android 11 y la extensión 13 de S, o superior, `androidx.pdf` usa el motor moderno, que
 * permite buscar texto y abrir PDF con contraseña. Por debajo usa el `PdfRenderer` clásico.
 */
val modernPdfRenderer: Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13

sealed interface OpenDocument : AutoCloseable {
    /** Null si este formato no se edita. */
    val session: CopySession? get() = null
    val unsaved: Boolean get() = session?.unsaved == true

    /** [base] es el archivo sin nuestras marcas, si las traía; entonces es lo que muestra [pdf]. */
    class Pdf(
        val pdf: PdfDocument,
        val source: Uri,
        val password: String?,
        val base: File?,
        val marks: PdfMarks,
    ) : OpenDocument {
        override val session get() = marks
        override fun close() {
            pdf.close()
            base?.delete()
        }
    }

    class Word(override val session: WordSession) : OpenDocument {
        override fun close() = Unit
    }

    class Excel(override val session: ExcelSession) : OpenDocument {
        override fun close() = session.close()
    }

    class PowerPoint(override val session: SlidesSession) : OpenDocument {
        override fun close() = session.file.close()
    }
}

private class UnsupportedFileException(@param:StringRes val reason: Int) : Exception()

sealed interface ViewerState {
    data object Empty : ViewerState
    data object Loading : ViewerState
    data class NeedsPassword(val uri: Uri, val wrongPassword: Boolean, val draft: Draft? = null) : ViewerState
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
    private val drafts = DraftStore(File(application.filesDir, "draft"))

    /** El guardado y el borrador no pueden escribir a la vez. */
    private val writing = Mutex()
    private val hurry = Channel<Unit>(Channel.CONFLATED)

    /** Documento del que es el borrador guardado; null si es de una sesión anterior o no hay. */
    private var draftOwner: OpenDocument? = null

    /** Cambios sin guardar de la última vez, a la espera de que se decida qué hacer con ellos. */
    var recoverable by mutableStateOf(drafts.load())
        private set

    init {
        // Restos de documentos que quedaron si Android cerró la app con uno abierto.
        viewModelScope.launch(Dispatchers.IO) {
            val yesterday = System.currentTimeMillis() - 24 * 60 * 60 * 1000
            application.cacheDir.listFiles { file -> file.isFile && file.lastModified() < yesterday }
                ?.forEach { it.delete() }
        }
    }

    /** Va guardando los cambios de [document] según se hacen, sin estorbar si el archivo es grande. */
    private suspend fun keepDraft(document: OpenDocument) {
        snapshotFlow { System.identityHashCode(document.session?.revision) }.conflate().collect {
            withTimeoutOrNull(2_000) { hurry.receive() }
            val started = SystemClock.elapsedRealtime()
            try {
                writing.withLock {
                    val ready = state as? ViewerState.Ready ?: return@withLock
                    val typed = (document as? OpenDocument.Excel)?.session?.halfTyped
                    val (type, write) = draftOf(document)
                    draftOwner = document
                    recoverable = null
                    withContext(Dispatchers.IO) { drafts.save(ready.uri.toString(), ready.name, type, typed, write) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ViewerViewModel", "No se pudo guardar el borrador", e)
            } catch (e: VirtualMachineError) {
                Log.w("ViewerViewModel", "Sin memoria para el borrador", e)
            }
            withTimeoutOrNull((SystemClock.elapsedRealtime() - started) * 5) { hurry.receive() }
        }
    }

    private fun draftOf(document: OpenDocument): Pair<DocumentType, (File) -> Unit> = when (document) {
        is OpenDocument.Pdf -> {
            val marks = document.marks.draft
            DocumentType.PDF to { file -> readNow(document.base?.toUri() ?: document.source) { writeMarks(it, document.password, marks, file) } }
        }
        is OpenDocument.Word -> DocumentType.WORD to document.session.draft()
        is OpenDocument.Excel -> DocumentType.EXCEL to document.session.draft()
        is OpenDocument.PowerPoint -> DocumentType.POWERPOINT to document.session.draft()
    }

    /** La app deja de verse y Android puede cerrarla cuando quiera. */
    fun saveDraftNow() {
        hurry.trySend(Unit)
    }

    fun recover() {
        val draft = recoverable ?: return
        recoverable = null
        load(draft.uri.toUri(), null, draft)
    }

    fun forgetDraft() {
        recoverable = null
        viewModelScope.launch(Dispatchers.IO) { drafts.delete() }
    }

    var recents by mutableStateOf(store.load())
        private set

    var state by mutableStateOf<ViewerState>(ViewerState.Empty)
        private set

    // Se ejecuta en el acto, así que va después de las propiedades que usa.
    init {
        viewModelScope.launch {
            snapshotFlow { (state as? ViewerState.Ready)?.document.let { it to (it?.unsaved == true) } }
                .collectLatest { (document, unsaved) ->
                    if (draftOwner != null && (document !== draftOwner || !unsaved)) {
                        draftOwner = null
                        withContext(Dispatchers.IO) { drafts.delete() }
                    }
                    if (document != null && unsaved) keepDraft(document)
                }
        }
    }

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

    fun open(uri: Uri, password: String? = null, draft: Draft? = null) = unlessUnsaved { load(uri, password, draft) }

    /** Con [draft], lo que se lee es el borrador, aunque el documento sigue siendo [uri]. */
    private fun load(uri: Uri, password: String?, draft: Draft?) {
        loadJob?.cancel()
        replaceState(ViewerState.Loading)
        loadJob = viewModelScope.launch {
            try {
                val name = draft?.name ?: displayName(uri)
                val type = draft?.type ?: typeOf(uri, name)
                val from = draft?.let { workingCopy(it.file) } ?: uri
                val recovered = draft != null
                val document = when (type) {
                    DocumentType.PDF -> openPdf(from, password, recovered)
                    DocumentType.WORD -> OpenDocument.Word(WordSession(readFile(from) { WordContent(Docx.read(it)) }, recovered))
                    DocumentType.EXCEL -> openExcel(from, recovered, draft?.typed)
                    DocumentType.POWERPOINT -> openPowerPoint(from, recovered)
                }
                if (recovered) draftOwner = document
                replaceState(ViewerState.Ready(document, uri, name))
                val key = uri.toString()
                if (store.keepAccess(key)) updateRecents(recents.withOpened(key, name, type))
            } catch (e: CancellationException) {
                throw e
            } catch (_: PdfPasswordException) {
                replaceState(
                    if (modernPdfRenderer) {
                        ViewerState.NeedsPassword(uri, wrongPassword = password != null, draft)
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

    private suspend fun openPdf(uri: Uri, password: String?, recovered: Boolean): OpenDocument.Pdf {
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
            return OpenDocument.Pdf(pdf, uri, password, base.takeIf { opened }, PdfMarks(marks.orEmpty(), recovered))
        } finally {
            if (!opened) base.delete()
        }
    }

    private suspend fun openExcel(uri: Uri, recovered: Boolean, typed: HalfTyped?): OpenDocument.Excel {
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
            return OpenDocument.Excel(ExcelSession(workbook, source, viewModelScope, completed = completed, recovered = recovered, typed = typed)).also { opened = true }
        } finally {
            if (!opened) source.delete()
        }
    }

    /** Las imágenes se leen del archivo según se ven, así que hay que conservarlo. */
    private suspend fun openPowerPoint(uri: Uri, recovered: Boolean): OpenDocument.PowerPoint {
        val source = withContext(Dispatchers.IO) { File.createTempFile("deck", null, getApplication<Application>().cacheDir) }
        var opened = false
        try {
            val file = readFile(uri) {
                it.copyTo(source, overwrite = true)
                PptxFile(source)
            }
            return OpenDocument.PowerPoint(SlidesSession(file, viewModelScope, recovered = recovered)).also { opened = true }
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

    fun savePowerPoint(document: OpenDocument.PowerPoint, uri: Uri) = document.session.commit {
        saveCopy(document, document.session, DocumentType.POWERPOINT, uri) { file ->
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
                val onSaved = writing.withLock { withContext(Dispatchers.IO) {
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
                } }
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
        DocumentType.entries.find { mime != null && (it.mime == mime || it.oldMime == mime) }
            ?: DocumentType.entries.find { type ->
                listOfNotNull(type.extension, type.oldExtension).any { name.endsWith(it, ignoreCase = true) }
            }
            ?: sniffType(uri)
    }

    /** Algunas apps entregan el archivo sin tipo ni nombre: se mira el contenido. */
    private fun sniffType(uri: Uri): DocumentType {
        val input = getApplication<Application>().contentResolver.openInputStream(uri) ?: return DocumentType.PDF
        return input.buffered().use { source ->
            source.mark(OLE_SIGNATURE.size)
            if (source.readNBytesCompat(OLE_SIGNATURE.size).contentEquals(OLE_SIGNATURE)) {
                return readRaw(uri) {
                    when (oldFormat(it)) {
                        OldFormat.WORD -> DocumentType.WORD
                        OldFormat.EXCEL -> DocumentType.EXCEL
                        OldFormat.PROTECTED -> throw UnsupportedFileException(R.string.office_protected)
                        else -> throw UnsupportedFileException(R.string.office_old)
                    }
                }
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
    private suspend fun <T> readFile(uri: Uri, read: (File) -> T): T = withContext(Dispatchers.IO) { readNow(uri, read) }

    private fun <T> readNow(uri: Uri, read: (File) -> T): T = readRaw(uri) { file ->
        val start = file.inputStream().use { it.readNBytesCompat(OLE_SIGNATURE.size) }
        if (!start.contentEquals(OLE_SIGNATURE)) return@readRaw read(file)
        // Los formatos antiguos (y los nuevos con contraseña) no son ZIP sino contenedores OLE.
        val modern = File.createTempFile("modern", null, getApplication<Application>().cacheDir)
        try {
            val lost = modernize(file, modern)
            read(modern).also { if (lost) viewModelScope.launch { toast(R.string.old_format_lost) } }
        } catch (e: OldOfficeException) {
            Log.w("ViewerViewModel", "No se pudo convertir", e)
            throw UnsupportedFileException(if (e.problem == OldOfficeException.Problem.PROTECTED) R.string.office_protected else R.string.office_old)
        } finally {
            modern.delete()
        }
    }

    private fun <T> readRaw(uri: Uri, read: (File) -> T): T {
        val application = getApplication<Application>()
        val copy = File.createTempFile("office", null, application.cacheDir)
        return try {
            val input = application.contentResolver.openInputStream(uri) ?: throw IOException("Sin contenido")
            input.use { source -> copy.outputStream().use { source.copyTo(it) } }
            read(copy)
        } finally {
            copy.delete()
        }
    }

    /** El borrador se irá sustituyendo por otros: se trabaja sobre una copia. */
    private suspend fun workingCopy(draft: File): Uri = withContext(Dispatchers.IO) {
        draft.copyTo(File.createTempFile("recovered", null, getApplication<Application>().cacheDir), overwrite = true).toUri()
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
