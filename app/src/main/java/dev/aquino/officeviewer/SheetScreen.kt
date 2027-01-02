package dev.aquino.officeviewer

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollable2DState
import androidx.compose.foundation.gestures.scrollable2D
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.aquino.officeviewer.xlsx.CellMatch
import dev.aquino.officeviewer.xlsx.CellPos
import dev.aquino.officeviewer.xlsx.CellRange
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.Sheet
import dev.aquino.officeviewer.xlsx.SheetCell
import dev.aquino.officeviewer.xlsx.columnName
import dev.aquino.officeviewer.xlsx.readableFormula
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext

/** Hasta dónde se busca hacia la izquierda un texto largo que asome por el borde. */
private const val SPILL_COLUMNS = 30

@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun SheetScreen(
    session: ExcelSession,
    name: String,
    lastPosition: () -> ReadingPosition?,
    onPositionChange: (ReadingPosition) -> Unit,
    onOpenOther: () -> Unit,
    onSave: (Uri) -> Unit,
) {
    val workbook = session.workbook
    val currentOnPositionChange by rememberUpdatedState(onPositionChange)
    val chooseCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DocumentType.EXCEL.mime)) {
        it?.let(onSave)
    }
    val suffix = stringResource(R.string.save_copy_suffix)
    // Se pregunta dónde guardar solo cuando lo escrito ya está aceptado.
    val save = {
        session.commit {
            val copy = session.copy
            if (copy != null) onSave(copy) else chooseCopy.launch(copyName(name, suffix, DocumentType.EXCEL.extension))
        }
    }
    val initial = remember { lastPosition()?.takeIf { it.page < workbook.sheets.size } }
    var sheetIndex by rememberSaveable { mutableIntStateOf(initial?.page ?: 0) }
    val sheet = workbook.sheets[sheetIndex]
    // En píxeles de Excel, para que no dependa del zoom.
    var scroll by remember { mutableStateOf(initial?.let { Offset(it.x, it.y) } ?: Offset.Zero) }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var viewed by remember(sheetIndex) { mutableStateOf<Pair<Int, Int>?>(null) }
    // Las fórmulas cuentan también las hojas ocultas.
    val position = workbook.all.indexOf(sheet)
    val active = session.active
    val selected = if (session.editing) active?.takeIf { it.sheet == position }?.let { it.row to it.column } else viewed
    val density = LocalDensity.current.density
    val grid = Grid(sheet, scroll, density * zoom, density, size)

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<CellMatch>?>(null) }
    var current by remember { mutableIntStateOf(0) }

    fun step(delta: Int) {
        val count = matches.orEmpty().size
        if (count > 0) current = (current + delta).mod(count)
    }

    fun show(index: Int) {
        if (index == sheetIndex) return
        sheetIndex = index
        scroll = Offset.Zero
    }

    BackHandler(enabled = searching) { searching = false }
    BackHandler(enabled = session.editing) { session.stopEditing() }

    LaunchedEffect(Unit) {
        snapshotFlow { ReadingPosition(sheetIndex, scroll.x, scroll.y) }.debounce(300).collect { currentOnPositionChange(it) }
    }
    LaunchedEffect(searching, query) {
        matches = null
        if (!searching || query.isBlank()) return@LaunchedEffect
        delay(200)
        val found = withContext(Dispatchers.Default) { workbook.find(query) }
        current = found.indexOfFirst { it.sheet >= sheetIndex }.coerceAtLeast(0)
        matches = found
    }
    LaunchedEffect(matches, current) {
        val match = matches.orEmpty().getOrNull(current) ?: return@LaunchedEffect
        show(match.sheet)
        viewed = match.row to match.column
        val target = Grid(workbook.sheets[match.sheet], scroll, density * zoom, density, size)
        scroll = target.scrollTo(match.row, match.column)
    }

    // Al bajar de celda, o al abrirse el teclado, la que se edita debe seguir a la vista.
    LaunchedEffect(active, size, session.editing) {
        if (!session.editing || active == null || active.sheet != position || size == IntSize.Zero) return@LaunchedEffect
        scroll = Grid(session.workbook.all[position], scroll, density * zoom, density, size).scrollTo(active.row, active.column)
    }

    Scaffold(
        topBar = {
            if (searching) {
                SearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    counter = matches?.let { if (it.isEmpty()) "0" else "${current + 1}/${it.size}" },
                    onPrevious = { step(-1) },
                    onNext = { step(1) },
                    onClose = { searching = false },
                )
            } else if (session.editing) {
                TopAppBar(
                    title = { Text(stringResource(R.string.edit_title)) },
                    navigationIcon = {
                        IconButton(onClick = session::stopEditing) {
                            Icon(painterResource(R.drawable.ic_check), stringResource(R.string.edit_done))
                        }
                    },
                    actions = {
                        IconButton(onClick = session::undo, enabled = session.canUndo) {
                            Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.edit_undo))
                        }
                        IconButton(onClick = session::redo, enabled = session.canRedo) {
                            Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.edit_redo))
                        }
                        SaveButton(session, save)
                    },
                )
            } else {
                TopAppBar(
                    title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    actions = {
                        IconButton(onClick = session::startEditing) {
                            Icon(painterResource(R.drawable.ic_edit), stringResource(R.string.edit))
                        }
                        IconButton(onClick = { searching = true }) {
                            Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search))
                        }
                        if (session.unsaved) SaveButton(session, save)
                        else TextButton(onClick = onOpenOther) { Text(stringResource(R.string.open_other)) }
                    },
                )
            }
        },
        bottomBar = {
            Surface {
                Column(Modifier.imePadding().navigationBarsPadding()) {
                    if (session.editing) CellEditor(session) else selected?.let { (row, column) -> CellDetail(row, column, sheet.rows[row]?.get(column)) }
                    if (workbook.sheets.size > 1) {
                        SecondaryScrollableTabRow(sheetIndex, edgePadding = 8.dp) {
                            workbook.sheets.forEachIndexed { index, it ->
                                Tab(index == sheetIndex, { show(index) }, text = { Text(it.name) })
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        val measurer = rememberTextMeasurer(cacheSize = 512)
        val colors = SheetColors(
            background = MaterialTheme.colorScheme.surface,
            text = MaterialTheme.colorScheme.onSurface,
            line = MaterialTheme.colorScheme.outlineVariant,
            border = MaterialTheme.colorScheme.outline,
            header = MaterialTheme.colorScheme.surfaceContainerHigh,
            headerText = MaterialTheme.colorScheme.onSurfaceVariant,
            selection = MaterialTheme.colorScheme.primary,
        )
        val found = remember(matches, sheetIndex) {
            matches.orEmpty().filter { it.sheet == sheetIndex }.mapTo(HashSet()) { it.row to it.column }
        }
        val description = stringResource(R.string.sheet_description, sheet.name)
        val scrollState = rememberScrollable2DState { delta ->
            val before = scroll
            scroll = grid.limit(before - delta / grid.unit)
            (before - scroll) * grid.unit
        }
        Canvas(
            Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()
                .clipToBounds()
                .onSizeChanged { size = it }
                .pinchZoom { change, center ->
                    val old = density * zoom
                    zoom = (zoom * change).coerceIn(0.4f, 4f)
                    val new = Grid(sheet, scroll, density * zoom, density, size)
                    val from = center - Offset(new.headerWidth, new.headerHeight)
                    scroll = new.limit(scroll + from / old - from / new.unit)
                }
                .scrollable2D(scrollState)
                .pointerInput(sheet, session.editing) {
                    fun grid() = Grid(sheet, scroll, density * zoom, density, size)
                    detectTapGestures { point ->
                        val cell = grid().cellAt(point)
                        if (!session.editing) viewed = cell
                        else if (cell != null) session.tap(CellPos(position, cell.first, cell.second))
                        else grid().headerAt(point)?.let { (row, column) ->
                            if (row != null) session.selectRow(position, row) else if (column != null) session.selectColumn(position, column)
                        }
                    }
                }
                // Mantener pulsado y arrastrar elige varias celdas.
                .pointerInput(position, session.editing) {
                    if (!session.editing) return@pointerInput
                    fun cellAt(point: Offset) = Grid(session.workbook.all[position], scroll, density * zoom, density, size).cellAt(point)
                        ?.let { (row, column) -> CellPos(position, row, column) }
                    detectDragGesturesAfterLongPress(
                        onDragStart = { point -> cellAt(point)?.let(session::startSelection) },
                        onDrag = { change, _ -> change.consume(); cellAt(change.position)?.let(session::selectTo) },
                    )
                }
                .semantics { contentDescription = description },
        ) {
            SheetPainter(this, grid, measurer, colors, found, selected, session.selection.takeIf { session.editing && active?.sheet == position }).draw()
        }
    }
}

/** Campo para escribir en la celda activa. */
@Composable
private fun CellEditor(session: ExcelSession) {
    if (session.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val active = session.active
    if (active == null) {
        Text(stringResource(R.string.cell_hint), Modifier.padding(16.dp))
        return
    }
    SheetFormatBar(session)
    val focus = remember { FocusRequester() }
    var digits by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val area = session.selection?.takeIf { it.top != it.bottom || it.left != it.right }
        Text(
            if (area == null) columnName(active.column) + (active.row + 1)
            else "${columnName(area.left)}${area.top + 1}:${columnName(area.right)}${area.bottom + 1}",
            Modifier.padding(end = 12.dp),
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold,
        )
        val label = stringResource(R.string.cell_content)
        OutlinedTextField(
            value = session.input,
            onValueChange = session::onInputChange,
            modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = label }
                .onPreviewKeyEvent { event ->
                    val enter = event.key == Key.Enter && !event.isShiftPressed
                    if (enter && event.type == KeyEventType.KeyDown) session.next()
                    enter
                },
            readOnly = session.blocked,
            isError = session.problem != null,
            supportingText = session.problem?.let { { Text(stringResource(it)) } },
            maxLines = 3,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences, autoCorrectEnabled = false, imeAction = ImeAction.Next,
                keyboardType = if (digits) KeyboardType.Decimal else KeyboardType.Text,
            ),
            keyboardActions = KeyboardActions(onNext = { session.next() }),
        )
        val change = stringResource(if (digits) R.string.keyboard_letters else R.string.keyboard_digits)
        TextButton(onClick = { digits = !digits }, Modifier.semantics { contentDescription = change }) {
            Text(if (digits) "ABC" else "123", Modifier.clearAndSetSemantics {})
        }
        IconButton(onClick = session::next, enabled = !session.busy) {
            Icon(painterResource(R.drawable.ic_check), stringResource(R.string.cell_accept))
        }
    }
    LaunchedEffect(active) { if (!session.blocked) focus.requestFocus() }
}

/** Contenido completo de la celda tocada, y la fórmula de la que sale. */
@Composable
private fun CellDetail(row: Int, column: Int, cell: SheetCell?) {
    Row(
        Modifier.fillMaxWidth().heightIn(max = 140.dp).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(
            columnName(column) + (row + 1),
            Modifier.padding(end = 16.dp),
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold,
        )
        SelectionContainer {
            Column {
                Text(cell?.text.orEmpty())
                cell?.formula?.let {
                    Text(
                        "=${readableFormula(it)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private class SheetColors(
    val background: Color,
    val text: Color,
    val line: Color,
    val border: Color,
    val header: Color,
    val headerText: Color,
    val selection: Color,
)

/** Pasa de celdas a píxeles de pantalla. [unit] es lo que mide en pantalla un píxel de Excel. */
private class Grid(val sheet: Sheet, val scroll: Offset, val unit: Float, density: Float, val size: IntSize) {
    val headerHeight = 24 * density
    val headerWidth = (14 + 8 * sheet.rowCount.toString().length) * density

    // Si lo inmovilizado llenara la pantalla no se podría ver el resto.
    val frozenColumns = sheet.frozenColumns.takeIf { sheet.columnStarts[it] * unit < size.width * 0.6f } ?: 0
    val frozenRows = sheet.frozenRows.takeIf { sheet.rowStarts[it] * unit < size.height * 0.6f } ?: 0
    val frozenWidth = sheet.columnStarts[frozenColumns]
    val frozenHeight = sheet.rowStarts[frozenRows]

    private val visibleWidth = ((size.width - headerWidth) / unit - frozenWidth).coerceAtLeast(0.0)
    private val visibleHeight = ((size.height - headerHeight) / unit - frozenHeight).coerceAtLeast(0.0)

    fun x(column: Int) =
        headerWidth + ((sheet.columnStarts[column] - if (column >= frozenColumns) scroll.x.toDouble() else 0.0) * unit).toFloat()

    fun y(row: Int) =
        headerHeight + ((sheet.rowStarts[row] - if (row >= frozenRows) scroll.y.toDouble() else 0.0) * unit).toFloat()

    fun width(from: Int, to: Int = from) = ((sheet.columnStarts[to + 1] - sheet.columnStarts[from]) * unit).toFloat()
    fun height(from: Int, to: Int = from) = ((sheet.rowStarts[to + 1] - sheet.rowStarts[from]) * unit).toFloat()

    val columns = visible(sheet.columnStarts, frozenColumns, frozenWidth + scroll.x, visibleWidth)
    val rows = visible(sheet.rowStarts, frozenRows, frozenHeight + scroll.y, visibleHeight)

    private fun visible(starts: DoubleArray, first: Int, from: Double, length: Double): IntRange {
        val start = indexAt(starts, from).coerceAtLeast(first)
        val end = indexAt(starts, from + length)
        return start..end
    }

    private fun indexAt(starts: DoubleArray, position: Double): Int {
        val found = starts.binarySearch(position)
        return (if (found >= 0) found else -found - 2).coerceIn(0, starts.size - 2)
    }

    fun limit(wanted: Offset) = Offset(
        wanted.x.coerceIn(0f, (sheet.columnStarts.last() - frozenWidth - visibleWidth).coerceAtLeast(0.0).toFloat()),
        wanted.y.coerceIn(0f, (sheet.rowStarts.last() - frozenHeight - visibleHeight).coerceAtLeast(0.0).toFloat()),
    )

    fun cellAt(point: Offset): Pair<Int, Int>? {
        if (point.x < headerWidth || point.y < headerHeight) return null
        val row = cellRow(point.y) ?: return null
        val column = cellColumn(point.x) ?: return null
        return sheet.mergeAt(row, column)?.let { it.top to it.left } ?: (row to column)
    }

    /** Fila o columna cuya cabecera está en [point]. */
    fun headerAt(point: Offset): Pair<Int?, Int?>? = when {
        point.x < headerWidth && point.y > headerHeight -> cellRow(point.y)?.let { it to null }
        point.y < headerHeight && point.x > headerWidth -> cellColumn(point.x)?.let { null to it }
        else -> null
    }

    private fun cellRow(y: Float): Int? {
        val at = (y - headerHeight) / unit
        val inSheet = if (at < frozenHeight) at.toDouble() else at.toDouble() + scroll.y
        return if (inSheet >= sheet.rowStarts.last()) null else indexAt(sheet.rowStarts, inSheet)
    }

    private fun cellColumn(x: Float): Int? {
        val at = (x - headerWidth) / unit
        val inSheet = if (at < frozenWidth) at.toDouble() else at.toDouble() + scroll.x
        return if (inSheet >= sheet.columnStarts.last()) null else indexAt(sheet.columnStarts, inSheet)
    }

    /** Desplazamiento que deja la celda centrada, o el actual si ya se ve entera. */
    fun scrollTo(row: Int, column: Int): Offset {
        fun along(starts: DoubleArray, index: Int, frozen: Int, frozenSize: Double, now: Float, visible: Double): Float {
            if (index < frozen) return now
            val start = starts[index] - frozenSize
            val end = starts[index + 1] - frozenSize
            return if (start >= now && end <= now + visible) now else ((start + end - visible) / 2).toFloat()
        }
        return limit(
            Offset(
                along(sheet.columnStarts, column, frozenColumns, frozenWidth, scroll.x, visibleWidth),
                along(sheet.rowStarts, row, frozenRows, frozenHeight, scroll.y, visibleHeight),
            ),
        )
    }
}

private class SheetPainter(
    private val scope: DrawScope,
    private val grid: Grid,
    private val measurer: TextMeasurer,
    private val colors: SheetColors,
    private val found: Set<Pair<Int, Int>>,
    private val selected: Pair<Int, Int>?,
    private val chosen: CellRange?,
) {
    private val sheet = grid.sheet
    private val padding = 3 * grid.unit

    fun draw() {
        val width = scope.size.width
        val height = scope.size.height
        val left = grid.headerWidth
        val top = grid.headerHeight
        val splitX = left + (grid.frozenWidth * grid.unit).toFloat()
        val splitY = top + (grid.frozenHeight * grid.unit).toFloat()
        val frozenColumns = 0 until grid.frozenColumns
        val frozenRows = 0 until grid.frozenRows

        region(grid.rows, grid.columns, Rect(splitX, splitY, width, height))
        region(frozenRows, grid.columns, Rect(splitX, top, width, splitY))
        region(grid.rows, frozenColumns, Rect(left, splitY, splitX, height))
        region(frozenRows, frozenColumns, Rect(left, top, splitX, splitY))

        scope.drawRect(colors.header, size = Size(width, top))
        scope.drawRect(colors.header, size = Size(left, height))
        scope.clipRect(splitX, 0f, width, top) { grid.columns.forEach(::columnHeader) }
        scope.clipRect(left, 0f, splitX, top) { frozenColumns.forEach(::columnHeader) }
        scope.clipRect(0f, splitY, left, height) { grid.rows.forEach(::rowHeader) }
        scope.clipRect(0f, top, left, splitY) { frozenRows.forEach(::rowHeader) }

        if (grid.frozenColumns > 0) scope.drawLine(colors.border, Offset(splitX, 0f), Offset(splitX, height), 2f)
        if (grid.frozenRows > 0) scope.drawLine(colors.border, Offset(0f, splitY), Offset(width, splitY), 2f)
    }

    private fun columnHeader(column: Int) =
        header(columnName(column), Rect(Offset(grid.x(column), 0f), Size(grid.width(column), grid.headerHeight)))

    private fun rowHeader(row: Int) =
        header((row + 1).toString(), Rect(Offset(0f, grid.y(row)), Size(grid.headerWidth, grid.height(row))))

    private fun header(label: String, area: Rect): Unit = with(scope) {
        if (area.width <= 0 || area.height <= 0) return
        val style = TextStyle(color = colors.headerText, fontSize = (minOf(12.dp.toPx(), area.height * 0.8f)).toSp())
        val text = measurer.measure(label, style, softWrap = false, maxLines = 1)
        clipRect(area.left, area.top, area.right, area.bottom) {
            drawText(text, topLeft = area.center - Offset(text.size.width / 2f, text.size.height / 2f))
        }
        drawLine(colors.line, area.topRight, area.bottomRight)
        drawLine(colors.line, area.bottomLeft, area.bottomRight)
    }

    private fun region(rows: IntRange, columns: IntRange, area: Rect) {
        if (rows.isEmpty() || columns.isEmpty() || area.width <= 0 || area.height <= 0) return
        val merges = sheet.merges.filter {
            it.top <= rows.last && it.bottom >= rows.first && it.left <= columns.last && it.right >= columns.first
        }
        fun merged(row: Int, column: Int) = merges.any { row in it.top..it.bottom && column in it.left..it.right }

        scope.clipRect(area.left, area.top, area.right, area.bottom) {
            for (row in rows) for (column in columns) {
                if (!merged(row, column)) background(row, column, cellArea(row, column))
            }
            merges.forEach { background(it.top, it.left, mergeArea(it)) }

            for (row in rows) {
                val cells = sheet.rows[row] ?: continue
                for (column in (columns.first - SPILL_COLUMNS).coerceAtLeast(0)..columns.last) {
                    val cell = cells[column] ?: continue
                    if (cell.text.isEmpty() || merged(row, column)) continue
                    val own = cellArea(row, column)
                    if (own.width > 0 && own.height > 0) text(cell, own, spillArea(cells, cell, column, own), row to column in found)
                }
            }
            merges.forEach { merge ->
                val area = mergeArea(merge)
                sheet.rows[merge.top]?.get(merge.left)?.takeIf { it.text.isNotEmpty() }
                    ?.let { text(it, area, area, merge.top to merge.left in found) }
            }
            chosen?.takeIf { it.top != it.bottom || it.left != it.right }?.let {
                val top = maxOf(it.top, rows.first)
                val left = maxOf(it.left, columns.first)
                val bottom = minOf(it.bottom, rows.last)
                val right = minOf(it.right, columns.last)
                if (top <= bottom && left <= right) {
                    val zone = Rect(cellArea(top, left).topLeft, cellArea(bottom, right).bottomRight)
                    drawRect(colors.selection.copy(alpha = 0.18f), zone.topLeft, zone.size)
                }
            }
            selected?.let { (row, column) ->
                val chosen = merges.find { it.top == row && it.left == column }?.let(::mergeArea)
                    ?: if (row in rows && column in columns) cellArea(row, column) else null
                chosen?.let { drawRect(colors.selection, it.topLeft, it.size, style = Stroke(2.dp.toPx())) }
            }
        }
    }

    private fun cellArea(row: Int, column: Int) =
        Rect(Offset(grid.x(column), grid.y(row)), Size(grid.width(column), grid.height(row)))

    private fun mergeArea(merge: CellRange) = Rect(
        Offset(grid.x(merge.left), grid.y(merge.top)),
        Size(grid.width(merge.left, merge.right), grid.height(merge.top, merge.bottom)),
    )

    private fun background(row: Int, column: Int, area: Rect) {
        if (area.width <= 0 || area.height <= 0) return
        val style = sheet.rows[row]?.get(column)?.style
        val fill = if (row to column in found) FOUND else style?.fill?.let(::rgb)
        if (fill != null) scope.drawRect(fill, area.topLeft, area.size)
        val line = if (style?.bordered == true) colors.border else colors.line
        // Un relleno tapa la cuadrícula, salvo que la celda tenga bordes.
        if (fill == null || style?.bordered == true) scope.drawRect(line, area.topLeft, area.size, style = Stroke(1f))
    }

    /** El texto que no cabe asoma sobre las celdas vacías de su derecha, como en Excel. */
    private fun spillArea(cells: Map<Int, SheetCell>, cell: SheetCell, column: Int, own: Rect): Rect {
        val style = cell.style
        if (cell.isNumber || style.wrap || (style.align ?: CellStyle.Align.START) != CellStyle.Align.START) return own
        var last = column
        while (last + 1 < sheet.columnCount && last - column < SPILL_COLUMNS && cells[last + 1]?.text.isNullOrEmpty()) last++
        return own.copy(right = own.left + grid.width(column, last))
    }

    private fun text(cell: SheetCell, own: Rect, area: Rect, isMatch: Boolean): Unit = with(scope) {
        val style = cell.style
        val background = if (isMatch) FOUND else style.fill?.let(::rgb) ?: colors.background
        val decorations = listOfNotNull(
            TextDecoration.Underline.takeIf { style.underline },
            TextDecoration.LineThrough.takeIf { style.strike },
        )
        val align = style.align ?: if (cell.isNumber) CellStyle.Align.END else CellStyle.Align.START
        val look = TextStyle(
            color = readable(style.color?.let(::rgb), background, colors.text),
            // De puntos a píxeles de Excel; la letra de Android es algo más ancha que Calibri.
            fontSize = (style.size * 4 / 3 * 0.92f * grid.unit).toSp(),
            fontWeight = if (style.bold) FontWeight.Bold else null,
            fontStyle = if (style.italic) FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
            textAlign = when (align) {
                CellStyle.Align.START -> TextAlign.Start
                CellStyle.Align.CENTER -> TextAlign.Center
                CellStyle.Align.END -> TextAlign.End
            },
        )
        val room = (area.width - padding * 2).coerceAtLeast(1f)
        val layout = if (style.wrap) {
            measurer.measure(cell.text, look, constraints = Constraints.fixedWidth(room.toInt().coerceAtMost(30_000)))
        } else {
            measurer.measure(cell.text.replace('\n', ' '), look, softWrap = false, maxLines = 1)
        }
        val width = layout.size.width.toFloat()
        val x = when (align) {
            CellStyle.Align.START -> area.left + padding
            CellStyle.Align.CENTER -> area.center.x - width / 2
            CellStyle.Align.END -> area.right - padding - width
        }
        val height = layout.size.height
        val y = when {
            height >= area.height -> if (style.wrap) area.top else area.center.y - height / 2f
            style.vertical == CellStyle.Align.START -> area.top
            style.vertical == CellStyle.Align.CENTER -> area.center.y - height / 2f
            else -> area.bottom - height
        }
        clipRect(area.left, area.top, area.right, area.bottom) {
            when {
                !cell.isNumber || width <= room -> drawText(layout, topLeft = Offset(x, y))
                // Un número cortado engañaría: se encoge un poco o, como Excel, se muestra ####.
                room / width >= 0.7f -> scale(room / width, Offset(own.right - padding, own.center.y)) {
                    drawText(layout, topLeft = Offset(own.right - padding - width, y))
                }
                else -> drawText(
                    measurer.measure("########", look, softWrap = false, maxLines = 1),
                    topLeft = Offset(own.left + padding, y),
                )
            }
        }
    }

    private companion object {
        val FOUND = Color(0xFFFFF59D)
    }
}
