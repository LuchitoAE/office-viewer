package dev.aquino.officeviewer

import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.aquino.officeviewer.docx.DocLayout
import dev.aquino.officeviewer.docx.Para
import dev.aquino.officeviewer.docx.Run
import dev.aquino.officeviewer.docx.RunStyle
import dev.aquino.officeviewer.docx.Segment
import dev.aquino.officeviewer.docx.WordContent
import dev.aquino.officeviewer.docx.WordItem
import dev.aquino.officeviewer.docx.WordMatch
import dev.aquino.officeviewer.docx.segments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext

/** Tamaño en pantalla del texto normal del documento, sea cual sea su tamaño en papel. */
private const val BODY_SP = 16f
private val PAGE_MARGIN = 20.dp
private val MIN_COLUMN = 60.dp

/** En las tablas el texto va algo más pequeño para que quepan más columnas. */
private const val TABLE_SCALE = 0.85f

/** Muestra el documento adaptado al ancho de la pantalla, no como páginas de papel. */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun WordScreen(
    session: WordSession,
    name: String,
    lastPosition: () -> ReadingPosition?,
    onPositionChange: (ReadingPosition) -> Unit,
    onOpenOther: () -> Unit,
    onSave: (Uri) -> Unit,
) {
    val content = session.content
    // Al guardar se pasa a la copia: la posición debe ir ya a su nombre.
    val currentOnPositionChange by rememberUpdatedState(onPositionChange)
    val chooseCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DocumentType.WORD.mime)) {
        it?.let(onSave)
    }
    val suffix = stringResource(R.string.save_copy_suffix)
    val save = {
        val copy = session.copy
        if (copy != null) onSave(copy) else chooseCopy.launch("${name.removeSuffix(".docx").removeSuffix(" $suffix")} $suffix.docx")
    }
    val initial = remember { lastPosition()?.takeIf { it.page < content.items.size } }
    val list = rememberLazyListState(initial?.page ?: 0, initial?.y?.toInt() ?: 0)
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<WordMatch>?>(null) }
    var current by remember { mutableIntStateOf(0) }

    fun step(delta: Int) {
        val count = matches.orEmpty().size
        if (count > 0) current = (current + delta).mod(count)
    }

    BackHandler(enabled = searching) { searching = false }
    BackHandler(enabled = session.editing) { session.stopEditing() }

    LaunchedEffect(Unit) {
        snapshotFlow { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
            .debounce(300)
            .collect { (item, offset) -> currentOnPositionChange(ReadingPosition(item, 0f, offset.toFloat())) }
    }
    LaunchedEffect(searching, query) {
        matches = null
        if (!searching || query.isBlank()) return@LaunchedEffect
        delay(200)
        val found = withContext(Dispatchers.Default) { content.find(query) }
        current = found.indexOfFirst { it.item >= list.firstVisibleItemIndex }.coerceAtLeast(0)
        matches = found
    }
    LaunchedEffect(matches, current) {
        val item = matches.orEmpty().getOrNull(current)?.item ?: return@LaunchedEffect
        // Un poco por debajo del borde, para ver también lo que lo precede.
        list.animateScrollToItem(item, -list.layoutInfo.viewportSize.height / 4)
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
                    actions = { SaveButton(session, save) },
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
        bottomBar = { if (session.editing) EditBar(session) },
    ) { padding ->
        BoxWithConstraints(
            Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()
                .pinchZoom { change, _ -> zoom = (zoom * change).coerceIn(0.6f, 3f) },
        ) {
            val look = Look(
                content = content,
                scale = BODY_SP / content.baseSize * zoom,
                background = MaterialTheme.colorScheme.surface,
                text = MaterialTheme.colorScheme.onSurface,
                link = MaterialTheme.colorScheme.primary,
                width = maxWidth - PAGE_MARGIN * 2,
                matches = matches.orEmpty().groupBy { it.paraId },
                currentMatch = matches.orEmpty().getOrNull(current),
                session = session.takeIf { it.editing },
            )
            // Las filas de una tabla ancha se desplazan juntas.
            val tableScrolls = remember { HashMap<Long, ScrollState>() }
            Selectable(enabled = !session.editing) {
                LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = PAGE_MARGIN, vertical = 16.dp),
                ) {
                    itemsIndexed(content.items, key = { _, item -> item.key }) { index, item ->
                        when (item) {
                            is WordItem.Paragraph -> {
                                val next = (content.items.getOrNull(index + 1) as? WordItem.Paragraph)?.para
                                val previous = (content.items.getOrNull(index - 1) as? WordItem.Paragraph)?.para
                                ParagraphView(item.para, look, look.width, previous, next)
                            }
                            is WordItem.Row -> TableRowView(
                                item,
                                look,
                                tableScrolls.getOrPut(item.tableKey) { ScrollState(0) },
                            )
                        }
                    }
                }
            }
        }
    }
}

private class Look(
    val content: WordContent,
    /** De puntos del documento a sp. */
    val scale: Float,
    val background: Color,
    val text: Color,
    val link: Color,
    val width: Dp,
    val matches: Map<Long, List<WordMatch>>,
    val currentMatch: WordMatch?,
    /** Solo mientras se edita. */
    val session: WordSession?,
)

@Composable
private fun Selectable(enabled: Boolean, content: @Composable () -> Unit) {
    // Al editar, tocar debe poner el cursor y no seleccionar para copiar.
    if (enabled) SelectionContainer(content = content) else content()
}

@Composable
private fun SaveButton(session: WordSession, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = session.unsaved && !session.saving) {
        Text(stringResource(if (session.copy == null) R.string.save_copy else R.string.save))
    }
}

@Composable
private fun EditBar(session: WordSession) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding().heightIn(min = 56.dp).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (session.activeId == null) {
                Text(stringResource(R.string.edit_hint), Modifier.weight(1f).padding(horizontal = 8.dp))
            } else {
                val style = session.style
                FormatButton("N", R.string.edit_bold, style.bold == true, SpanStyle(fontWeight = FontWeight.Bold)) { on ->
                    session.format { it.copy(bold = on) }
                }
                FormatButton("K", R.string.edit_italic, style.italic == true, SpanStyle(fontStyle = FontStyle.Italic)) { on ->
                    session.format { it.copy(italic = on) }
                }
                FormatButton("S", R.string.edit_underline, style.underline == true, SpanStyle(textDecoration = TextDecoration.Underline)) { on ->
                    session.format { it.copy(underline = on) }
                }
                IconToggleButton(session.inBulletList, { session.toggleBullets() }) {
                    Icon(painterResource(R.drawable.ic_list), stringResource(R.string.edit_bullets))
                }
            }
            IconButton(onClick = session::undo, enabled = session.canUndo) {
                Icon(painterResource(R.drawable.ic_undo), stringResource(R.string.edit_undo))
            }
            IconButton(onClick = session::redo, enabled = session.canRedo) {
                Icon(painterResource(R.drawable.ic_redo), stringResource(R.string.edit_redo))
            }
        }
    }
}

@Composable
private fun FormatButton(letter: String, @StringRes label: Int, on: Boolean, style: SpanStyle, onChange: (Boolean) -> Unit) {
    val description = stringResource(label)
    IconToggleButton(on, onChange, Modifier.semantics { contentDescription = description }) {
        Text(
            buildAnnotatedString { withStyle(style) { append(letter) } },
            Modifier.clearAndSetSemantics {},
            fontSize = 20.sp,
        )
    }
}

@Composable
private fun ParagraphView(para: Para, look: Look, width: Dp, previous: Para? = null, next: Para? = null) {
    val styles = look.content.doc.styles
    val layout = remember(para) { styles.layout(para, look.content.doc.numbering) }
    val segments = remember(para) { para.segments() }
    val label = look.content.labels[para.id]
    val fill = layout.shading?.let(::rgb)
    val background = fill ?: look.background

    // En una pantalla estrecha las sangrías de papel dejarían el texto sin sitio.
    fun indent(points: Float) = points.dp.coerceIn(0.dp, width * 0.4f)
    fun joined(other: Para?) = layout.contextual && other?.props?.styleId == para.props.styleId
    val hanging = (-layout.firstLine).coerceAtLeast(0f)

    val sizes = para.runs.filter { !it.isObject }.map { styles.effective(para, it).size ?: look.content.baseSize }
    val style = TextStyle(
        color = readable(null, background, look.text),
        fontSize = ((sizes.maxOrNull() ?: look.content.baseSize) * look.scale).sp,
        lineHeight = (1.2f * (layout.lineMultiple ?: 1f).coerceIn(1f, 3f)).em,
        textAlign = when (styles.align(para)) {
            "center" -> TextAlign.Center
            "right", "end" -> TextAlign.End
            "both", "distribute" -> TextAlign.Justify
            else -> TextAlign.Start
        },
        textIndent = if (label != null) null else TextIndent(
            firstLine = layout.firstLine.coerceAtLeast(0f).sp,
            restLine = hanging.sp,
        ),
    )
    val isHeading = styles.headingLevel(para.props.styleId) != null

    Column(
        Modifier.width(width)
            .padding(
                top = if (joined(previous)) 0.dp else layout.spaceBefore.dp,
                bottom = if (joined(next)) 0.dp else layout.spaceAfter.dp,
            )
            .then(if (fill != null) Modifier.background(fill) else Modifier)
            .padding(start = indent(layout.left - hanging), end = indent(layout.right))
            .then(if (isHeading) Modifier.semantics { heading() } else Modifier),
    ) {
        segments.forEachIndexed { index, segment ->
            when (segment) {
                is Segment.Text -> {
                    val text = remember(para, segment, look.matches[para.id], look.currentMatch, look.scale, background, look.session) {
                        styledText(para, segment, look, background)
                    }
                    Row {
                        if (label != null && index == 0) {
                            Text(label, Modifier.widthIn(min = hanging.coerceIn(18f, 48f).dp).padding(end = 6.dp), style = style)
                        }
                        when {
                            look.session == null -> Text(text, Modifier.weight(1f), style = style)
                            look.session.activeId == para.id -> ParagraphField(look.session, para, text, style, Modifier.weight(1f))
                            else -> TappableText(look.session, para, text, style, Modifier.weight(1f))
                        }
                    }
                }
                is Segment.Picture -> Picture(segment.run, look, width)
                is Segment.TextBox -> Text(
                    segment.text,
                    Modifier.padding(vertical = 4.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(8.dp),
                    style = style.copy(textIndent = null),
                )
                is Segment.Formula -> Text(segment.text, style = style.copy(fontStyle = FontStyle.Italic))
                Segment.Unsupported -> Missing(R.string.word_graphic_unsupported)
            }
        }
    }
}

@Composable
private fun TappableText(session: WordSession, para: Para, text: AnnotatedString, style: TextStyle, modifier: Modifier) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val context = LocalContext.current
    Text(
        text,
        modifier.pointerInput(para) {
            detectTapGestures { point ->
                if (session.canEdit(para)) session.activate(para.id, layout?.getOffsetForPosition(point) ?: para.length)
                else Toast.makeText(context, R.string.edit_objects, Toast.LENGTH_SHORT).show()
            }
        },
        style = style,
        onTextLayout = { layout = it },
    )
}

@Composable
private fun ParagraphField(session: WordSession, para: Para, text: AnnotatedString, style: TextStyle, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    // El campo guarda texto plano; el formato del documento se pinta encima, letra por letra.
    val painted = remember(text) {
        VisualTransformation { plain ->
            val styled = buildAnnotatedString { append(WordSession.MARK); append(text) }
            TransformedText(if (styled.length == plain.length) styled else plain, OffsetMapping.Identity)
        }
    }
    val inputKey = session.inputKey
    key(inputKey) {
        BasicTextField(
            value = session.input,
            onValueChange = { session.onInputChange(inputKey, it) },
            modifier = modifier.focusRequester(focus),
            readOnly = session.saving,
            textStyle = style,
            visualTransformation = painted,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        )
        LaunchedEffect(para.id) { focus.requestFocus() }
    }
}

@Composable
private fun TableRowView(row: WordItem.Row, look: Look, scroll: ScrollState) {
    val cells = row.table.rows[row.index]
    val grid = row.table.widths
    val columns = maxOf(grid.size, cells.sumOf { DocLayout.span(it) }, 1)
    val gridTotal = grid.sum()
    // 1 dp menos para que el borde derecho no quede cortado.
    val widths = List(columns) { i ->
        val share = if (grid.size == columns && gridTotal > 0) grid[i].toFloat() / gridTotal else 1f / columns
        ((look.width - 1.dp) * share).coerceAtLeast(MIN_COLUMN)
    }
    val border = if (row.bordered) MaterialTheme.colorScheme.outline else Color.Transparent

    Row(Modifier.horizontalScroll(scroll).height(IntrinsicSize.Min)) {
        var column = 0
        cells.forEach { cell ->
            val span = DocLayout.span(cell)
            val end = (column + span).coerceAtMost(columns)
            val width = widths.subList(column, end).fold(0.dp) { sum, it -> sum + it }
            column = end
            val fill = DocLayout.cellFill(cell)?.let(::rgb)
            Column(
                Modifier.width(width).fillMaxHeight()
                    .then(if (fill != null) Modifier.background(fill) else Modifier)
                    .border(0.5.dp, border)
                    .padding(6.dp),
            ) {
                val inner = look.inCell(fill ?: look.background)
                cell.paras.forEach { ParagraphView(it, inner, (width - 12.dp).coerceAtLeast(0.dp)) }
            }
        }
    }
}

private fun Look.inCell(fill: Color) =
    Look(content, scale * TABLE_SCALE, fill, text, link, width, matches, currentMatch, session)

@Composable
private fun Picture(run: Run, look: Look, width: Dp) {
    val density = LocalDensity.current
    val maxPixels = with(density) { width.roundToPx() }.coerceAtLeast(1)
    val picture by produceState<Result<ImageBitmap>?>(null, run.image, maxPixels) {
        value = withContext(Dispatchers.IO) {
            runCatching { decode(look.content.doc.bytes(run.image!!)!!, maxPixels) }
        }
    }
    val size = run.imageSize?.takeIf { it.first > 0 && it.second > 0 }
    // El tamaño del documento reserva el hueco antes de decodificar, para que el texto no salte.
    val shownWidth = size?.let { (it.first * look.scale).dp.coerceAtMost(width) }
    val bitmap = picture?.getOrNull()
    when {
        bitmap != null -> Image(
            bitmap,
            contentDescription = stringResource(R.string.word_picture),
            modifier = if (shownWidth != null) {
                Modifier.size(shownWidth, shownWidth * (size.second / size.first))
            } else {
                Modifier.widthIn(max = width)
            },
            contentScale = if (shownWidth != null) ContentScale.FillBounds else ContentScale.Fit,
        )
        picture != null -> Missing(R.string.word_picture_unsupported)
        shownWidth != null -> Box(Modifier.size(shownWidth, shownWidth * (size.second / size.first)))
    }
}

@Composable
private fun Missing(message: Int) = Text(
    stringResource(message),
    Modifier.fillMaxWidth().padding(vertical = 4.dp)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(12.dp),
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** Decodifica al tamaño de la pantalla: las fotos de un documento pueden ser enormes. */
private fun decode(bytes: ByteArray, maxWidth: Int): ImageBitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    var sample = 1
    while (options.outWidth / (sample * 2) >= maxWidth) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)).asImageBitmap()
}

private fun styledText(para: Para, segment: Segment.Text, look: Look, background: Color): AnnotatedString =
    buildAnnotatedString {
        // Mismo largo que el original, para que los rangos de búsqueda sigan valiendo.
        append(para.text.substring(segment.start, segment.end).replace('\u2028', '\n'))
        val styles = look.content.doc.styles
        var position = 0
        for (run in para.runs) {
            val start = maxOf(position, segment.start) - segment.start
            val end = minOf(position + run.text.length, segment.end) - segment.start
            position += run.text.length
            if (start >= end || run.isObject) continue
            val target = run.linkTarget?.takeIf { url ->
                listOf("https://", "http://", "mailto:").any { url.startsWith(it, ignoreCase = true) }
            }
            addStyle(spanStyle(styles.effective(para, run), look, background, isLink = target != null), start, end)
            if (target != null && look.session == null) addLink(LinkAnnotation.Url(target), start, end)
        }
        look.matches[para.id].orEmpty().forEach { match ->
            val start = maxOf(match.range.first, segment.start) - segment.start
            val end = minOf(match.range.last + 1, segment.end) - segment.start
            if (start < end) {
                val color = if (match === look.currentMatch) Color(0xFFFFB74D) else Color(0xFFFFF59D)
                addStyle(SpanStyle(color = Color.Black, background = color), start, end)
            }
        }
    }

private fun spanStyle(run: RunStyle, look: Look, background: Color, isLink: Boolean): SpanStyle {
    val highlight = run.highlight?.let { HIGHLIGHTS[it] }
    val decorations = listOfNotNull(
        TextDecoration.Underline.takeIf { run.underline == true || isLink },
        TextDecoration.LineThrough.takeIf { run.strike == true },
    )
    val size = (run.size ?: look.content.baseSize) * look.scale
    return SpanStyle(
        color = if (isLink) look.link else readable(run.color?.let(::rgb), highlight ?: background, look.text),
        fontSize = (if (run.vert != null) size * 0.7f else size).sp,
        fontWeight = if (run.bold == true) FontWeight.Bold else null,
        fontStyle = if (run.italic == true) FontStyle.Italic else null,
        fontFamily = fontFamily(run.font),
        baselineShift = when (run.vert) {
            "superscript" -> BaselineShift(0.35f)
            "subscript" -> BaselineShift(-0.15f)
            else -> null
        },
        background = highlight ?: Color.Unspecified,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
    )
}

private fun fontFamily(name: String?): FontFamily? = when {
    name == null -> null
    SERIF.any { name.contains(it, ignoreCase = true) } -> FontFamily.Serif
    MONOSPACE.any { name.contains(it, ignoreCase = true) } -> FontFamily.Monospace
    else -> null
}

private val SERIF = listOf("Times", "Georgia", "Cambria", "Garamond", "Palatino", "Bookman", "Serif")
private val MONOSPACE = listOf("Courier", "Consolas", "Mono")

private val HIGHLIGHTS = mapOf(
    "yellow" to Color(0xFFFFFF00), "green" to Color(0xFF00FF00), "cyan" to Color(0xFF00FFFF),
    "magenta" to Color(0xFFFF00FF), "blue" to Color(0xFF0000FF), "red" to Color(0xFFFF0000),
    "darkBlue" to Color(0xFF000080), "darkCyan" to Color(0xFF008080), "darkGreen" to Color(0xFF008000),
    "darkMagenta" to Color(0xFF800080), "darkRed" to Color(0xFF800000), "darkYellow" to Color(0xFF808000),
    "darkGray" to Color(0xFF808080), "lightGray" to Color(0xFFC0C0C0), "black" to Color.Black, "white" to Color.White,
)
