package dev.aquino.officeviewer

import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box as Layout
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPoint
import androidx.pdf.compose.PdfViewerState
import dev.aquino.officeviewer.pdf.Box
import dev.aquino.officeviewer.pdf.InkMark
import dev.aquino.officeviewer.pdf.Mark
import dev.aquino.officeviewer.pdf.NoteMark
import dev.aquino.officeviewer.pdf.Spot
import dev.aquino.officeviewer.pdf.TextMark
import dev.aquino.officeviewer.pdf.TextStyle
import dev.aquino.officeviewer.pdf.joinLines
import dev.aquino.officeviewer.pdf.textWidth
import dev.aquino.officeviewer.pdf.underlineWidth
import dev.aquino.officeviewer.pdf.unwritable
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Medidas en puntos PDF. */
private const val PEN_WIDTH = 2f
private const val BAND_HEIGHT = 14f
private const val MIN_BAND = 4f

private const val MIN_NOTE = 80f
private const val NOTE_MARGIN = 10f

private val ERASER_REACH = 12.dp
private val NOTE_REACH = 8.dp

/** Dibuja las marcas sobre el visor y, mientras se anota, se queda con los gestos. */
@OptIn(ExperimentalPdfApi::class)
@Composable
fun MarkLayer(marks: PdfMarks, document: PdfDocument, pdf: PdfViewerState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    /** Lo que se está trazando, todavía sin añadir. */
    var draft by remember { mutableStateOf<Mark?>(null) }

    /** La nota que se está arrastrando, que mientras tanto no se dibuja en su sitio. */
    var lifted by remember { mutableStateOf<Mark?>(null) }

    fun spotAt(offset: Offset): Pair<Int, Spot>? =
        pdf.visibleOffsetToPdfPoint(offset)?.let { it.pageNum to Spot(it.x, it.y) }

    fun transform(centroid: Offset, pan: Offset, zoom: Float) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pdf.zoomScroll {
                val anchor = pdf.visibleOffsetToPdfPoint(centroid - pan)
                if (zoom != 1f) zoomTo(pdf.zoom * zoom)
                val now = anchor?.let(pdf::pdfPointToVisibleOffset) ?: (centroid - pan)
                scrollBy(now - centroid)
            }
        }
    }

    val gestures = if (!marks.editing) Modifier else Modifier.pointerInput(marks, document) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val tool = marks.tool
            val color = marks.color
            val start = spotAt(down.position)
            val trace = mutableListOf<Spot>()
            var finding: Job? = null
            val held = if (tool != MarkTool.NOTE || start == null) null else marks.marks.filterIsInstance<NoteMark>()
                .lastOrNull { it.page == start.first && it.isNear(start.second, NOTE_REACH.toPx() / pointScale(pdf, it.page)) }

            fun follow(position: Offset) {
                val (page, spot) = spotAt(position) ?: return
                if (start == null || page != start.first) return // cada marca vive en una sola página
                when (tool) {
                    MarkTool.ERASER -> {
                        val reach = ERASER_REACH.toPx() / pointScale(pdf, page)
                        marks.erase(marks.marks.filter { it.page == page && it.isNear(spot, reach) })
                    }
                    MarkTool.PEN -> {
                        if (trace.lastOrNull() == spot) return
                        trace += spot
                        draft = InkMark(page, color, PEN_WIDTH, trace.toList())
                    }
                    MarkTool.NOTE -> if (held != null) {
                        val at = Spot(held.at.x + spot.x - start.second.x, held.at.y + spot.y - start.second.y)
                        lifted = held
                        draft = held.with(at = at)
                    }
                    MarkTool.HIGHLIGHT, MarkTool.UNDERLINE -> {
                        finding?.cancel()
                        finding = scope.launch {
                            val style = if (tool == MarkTool.HIGHLIGHT) TextStyle.HIGHLIGHT else TextStyle.UNDERLINE
                            val boxes = document.boxesBetween(page, start.second, spot)
                            draft = if (boxes.isEmpty()) null else TextMark(page, color, style, boxes)
                        }
                    }
                }
            }

            if (tool == MarkTool.PEN) follow(down.position)
            var moving = false // con dos dedos se mueve la página
            var dragging = false
            var last = down.position
            while (true) {
                val event = awaitPointerEvent()
                val fingers = event.changes.count { it.pressed }
                if (fingers > 1 && !moving) {
                    moving = true
                    finding?.cancel()
                    draft = null
                    lifted = null
                }
                if (moving) {
                    if (fingers > 1) transform(event.calculateCentroid(), event.calculatePan(), event.calculateZoom())
                } else {
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (tool == MarkTool.PEN) change.historical.forEach { follow(it.position) }
                    if (tool == MarkTool.NOTE && !dragging) dragging = (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                    if (change.position != last && (tool != MarkTool.NOTE || dragging)) {
                        last = change.position
                        follow(last)
                    }
                }
                event.changes.forEach { it.consume() }
                if (fingers == 0) break
            }
            if (moving) return@awaitEachGesture
            if (tool == MarkTool.ERASER) {
                follow(last)
            } else if (tool == MarkTool.NOTE) {
                val moved = draft
                if (held != null && moved != null) marks.replace(held, moved)
                else if (held != null) marks.startNote(held)
                else if (start != null && !dragging) scope.launch {
                    val width = document.pageWidth(start.first)
                    // Centrada en el dedo y con sitio para escribir aunque se toque junto al borde.
                    val x = start.second.x.coerceIn(0f, (width - MIN_NOTE).coerceAtLeast(0f))
                    marks.startNote(start.first, Spot(x, (start.second.y - 8f).coerceAtLeast(0f)), width - x - NOTE_MARGIN)
                }
                draft = null
                lifted = null
            } else {
                // Antes de fijar la marca hay que esperar a que se localice el texto.
                val search = finding
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    search?.join()
                    if (search?.isCancelled != true) draft?.let(marks::add)
                    draft = null
                }
            }
        }
    }

    val hint = stringResource(R.string.mark_area)
    Canvas(modifier.clipToBounds().then(gestures).then(if (marks.editing) Modifier.semantics { contentDescription = hint } else Modifier)) {
        // Leerlos aquí hace que se redibuje al mover o ampliar la página.
        pdf.firstVisiblePageOffset
        pdf.zoom
        val visible = pdf.firstVisiblePage until pdf.firstVisiblePage + pdf.visiblePagesCount
        marks.marks.forEach { if (it.page in visible && it !== lifted) drawMark(it, pdf) }
        draft?.let { drawMark(it, pdf) }
    }
}

/** Píxeles de pantalla por punto PDF. */
@OptIn(ExperimentalPdfApi::class)
private fun pointScale(pdf: PdfViewerState, page: Int): Float {
    val a = pdf.pdfPointToVisibleOffset(PdfPoint(page, 0f, 0f))
    val b = pdf.pdfPointToVisibleOffset(PdfPoint(page, 100f, 0f))
    return ((b.x - a.x) / 100f).takeIf { it > 0f } ?: 1f
}

@OptIn(ExperimentalPdfApi::class)
private fun DrawScope.drawMark(mark: Mark, pdf: PdfViewerState) {
    val origin = pdf.pdfPointToVisibleOffset(PdfPoint(mark.page, 0f, 0f))
    val scale = pointScale(pdf, mark.page)
    fun place(x: Float, y: Float) = Offset(origin.x + x * scale, origin.y + y * scale)
    val color = rgb(mark.color)
    when (mark) {
        is TextMark -> mark.boxes.forEach { box ->
            if (mark.style == TextStyle.HIGHLIGHT) {
                val size = Size((box.right - box.left) * scale, (box.bottom - box.top) * scale)
                // Con colores opacos equivale a Multiply, que antes de Android 10 taparía el texto.
                drawRect(color, place(box.left, box.top), size, blendMode = BlendMode.Modulate)
            } else {
                drawLine(color, place(box.left, box.bottom), place(box.right, box.bottom), underlineWidth(box) * scale)
            }
        }
        is NoteMark -> drawIntoCanvas { canvas ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = 0xFF000000.toInt() or mark.color
                typeface = Typeface.SANS_SERIF
                textSize = mark.size * scale
            }
            mark.lines.forEachIndexed { i, line ->
                // La letra del teléfono no es Helvetica: se ajusta para que ocupe lo mismo que en la copia.
                paint.textScaleX = 1f
                val natural = paint.measureText(line)
                if (natural > 0) paint.textScaleX = textWidth(line, mark.size) * scale / natural
                val (x, y) = place(mark.at.x, mark.baseline(i))
                canvas.nativeCanvas.drawText(line, x, y, paint)
            }
        }
        is InkMark -> {
            val first = mark.points.first()
            if (mark.points.size == 1) {
                drawCircle(color, mark.width * scale / 2, place(first.x, first.y))
            } else {
                val path = Path()
                mark.points.forEachIndexed { i, p ->
                    val (x, y) = place(p.x, p.y)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = Stroke(mark.width * scale, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

private suspend fun PdfDocument.pageWidth(page: Int): Float = try {
    getPageInfo(page).width.toFloat()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w("PdfMarkUi", "No se sabe el tamaño de la página", e)
    595f
}

/** Cuadro para escribir o corregir una nota. */
@Composable
fun NoteDialog(marks: PdfMarks) {
    val note = marks.note ?: return
    val rejected = unwritable(note.text)
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = { marks.note = null },
        title = { Text(stringResource(if (note.original == null) R.string.note_new else R.string.note_edit)) },
        text = {
            Column {
                var field by remember { mutableStateOf(TextFieldValue(note.text, TextRange(note.text.length))) }
                OutlinedTextField(
                    value = field,
                    onValueChange = {
                        field = it
                        marks.note = note.copy(text = it.text)
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    label = { Text(stringResource(R.string.note_text)) },
                    isError = rejected.isNotEmpty(),
                    supportingText = if (rejected.isEmpty()) null else {
                        { Text(stringResource(R.string.note_unwritable, rejected)) }
                    },
                    maxLines = 6,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val names = listOf(R.string.note_small, R.string.note_normal, R.string.note_large)
                    NOTE_SIZES.zip(names).forEach { (size, name) ->
                        FilterChip(note.size == size, { marks.note = note.copy(size = size) }, { Text(stringResource(name)) })
                    }
                }
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(onClick = marks::finishNote, enabled = rejected.isEmpty()) { Text(stringResource(R.string.note_done)) }
        },
        dismissButton = { TextButton(onClick = { marks.note = null }) { Text(stringResource(R.string.cancel)) } },
    )
}

/** Las líneas de texto entre dos puntos o, donde no hay texto (un escaneo), una franja recta. */
private suspend fun PdfDocument.boxesBetween(page: Int, start: Spot, end: Spot): List<Box> {
    if (modernPdfRenderer) {
        try {
            val selection = getSelectionBounds(page, PointF(start.x, start.y), PointF(end.x, end.y))
            val lines = selection?.selectedContents.orEmpty().flatMap { it.bounds }
                .map { Box(it.left, it.top, it.right, it.bottom) }
            joinLines(lines).ifEmpty { null }?.let { return it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PdfMarkUi", "No se pudo localizar el texto", e)
        }
    }
    if (abs(end.x - start.x) < MIN_BAND) return emptyList()
    return listOf(
        Box(minOf(start.x, end.x), start.y - BAND_HEIGHT / 2, maxOf(start.x, end.x), start.y + BAND_HEIGHT / 2),
    )
}

@Composable
fun MarkBar(marks: PdfMarks) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        BoxWithConstraints(Modifier.navigationBarsPadding().padding(horizontal = 4.dp)) {
            // En horizontal, en una sola fila: la altura hace falta para la página.
            if (maxWidth >= 600.dp) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MarkColors(marks, Modifier.weight(1f))
                    MarkTools(marks, Modifier.weight(1f))
                }
            } else {
                Column {
                    MarkColors(marks, Modifier.fillMaxWidth().padding(top = 4.dp))
                    MarkTools(marks, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun MarkColors(marks: PdfMarks, modifier: Modifier) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (marks.tool == MarkTool.ERASER) {
            Text(stringResource(R.string.mark_eraser_hint), Modifier.padding(12.dp))
        }
        marks.tool.colors.forEachIndexed { i, color ->
            val selected = color == marks.color
            val label = stringResource(R.string.mark_color, i + 1)
            Layout(
                Modifier.size(48.dp).clip(CircleShape)
                    .selectable(selected) { marks.choose(color) }
                    .semantics { contentDescription = label },
                contentAlignment = Alignment.Center,
            ) {
                val outline = MaterialTheme.colorScheme.run { if (selected) onSurface else outlineVariant }
                Layout(
                    Modifier.size(if (selected) 34.dp else 26.dp)
                        .border(if (selected) 3.dp else 1.dp, outline, CircleShape)
                        .padding(if (selected) 5.dp else 1.dp)
                        .background(rgb(color), CircleShape)
                        .size(34.dp),
                )
            }
        }
    }
}

@Composable
private fun MarkTools(marks: PdfMarks, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.SpaceEvenly) {
        val toolColors = IconButtonDefaults.iconToggleButtonColors(
            checkedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            checkedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        MarkTool.entries.forEach { tool ->
            IconToggleButton(marks.tool == tool, { marks.tool = tool }, colors = toolColors) {
                Icon(painterResource(tool.icon), stringResource(tool.label))
            }
        }
        IconButton(onClick = marks::undo, enabled = marks.canUndo) {
            Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.edit_undo))
        }
        IconButton(onClick = marks::redo, enabled = marks.canRedo) {
            Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.edit_redo))
        }
    }
}
