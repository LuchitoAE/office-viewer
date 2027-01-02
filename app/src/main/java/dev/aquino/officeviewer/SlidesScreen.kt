package dev.aquino.officeviewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.aquino.officeviewer.pptx.PptxFile
import dev.aquino.officeviewer.pptx.SlideMatch
import dev.aquino.officeviewer.pptx.TextChange
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.withContext

private val GAP = 12.dp
private const val MAX_ZOOM = 5f

/** Muestra las diapositivas una debajo de otra, ajustadas a la pantalla. */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun SlidesScreen(
    session: SlidesSession,
    name: String,
    lastPosition: () -> ReadingPosition?,
    onPositionChange: (ReadingPosition) -> Unit,
    onOpenOther: () -> Unit,
    onSave: (Uri) -> Unit,
) {
    val deck = session.deck
    val chooseCopy = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DocumentType.POWERPOINT.mime)) {
        it?.let(onSave)
    }
    val suffix = stringResource(R.string.save_copy_suffix)
    val save = {
        session.commit {
            val copy = session.copy
            if (copy != null) onSave(copy) else chooseCopy.launch(copyName(name, suffix, DocumentType.POWERPOINT.extension))
        }
    }
    val initial = remember { lastPosition()?.takeIf { it.page < deck.slides.size } }
    val list = rememberLazyListState(initial?.page ?: 0)
    // Desplazamiento hacia los lados, en píxeles, cuando está ampliada.
    var pan by rememberSaveable { mutableFloatStateOf(0f) }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    val images = remember { SlideImages(session.file) }
    DisposableEffect(Unit) { onDispose(images::clear) }

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<SlideMatch>?>(null) }
    var current by remember { mutableIntStateOf(0) }
    val currentMatch = matches.orEmpty().getOrNull(current)

    fun step(delta: Int) {
        val count = matches.orEmpty().size
        if (count > 0) current = (current + delta).mod(count)
    }

    BackHandler(enabled = searching) { searching = false }
    BackHandler(enabled = session.editing) { session.stopEditing() }
    // Con el teclado abierto queda poco sitio: que se vea la diapositiva que se está cambiando.
    LaunchedEffect(session.active?.slide) { session.active?.let { list.animateScrollToItem(it.slide) } }
    LaunchedEffect(searching, query) {
        matches = null
        if (!searching || query.isBlank()) return@LaunchedEffect
        delay(200)
        val found = withContext(Dispatchers.Default) { deck.find(query) }
        current = found.indexOfFirst { it.slide >= list.firstVisibleItemIndex }.coerceAtLeast(0)
        matches = found
    }
    LaunchedEffect(currentMatch) { currentMatch?.let { list.animateScrollToItem(it.slide) } }

    val shown by remember { derivedStateOf { list.currentItem() } }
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
                        Text("${shown + 1}/${deck.slides.size}", style = MaterialTheme.typography.labelLarge)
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
        bottomBar = { if (session.editing) BoxEditor(session) },
        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize().clipToBounds()) {
            val density = LocalDensity.current.density
            // Que quepa entera también con el teléfono tumbado.
            val fitted = minOf(maxWidth, maxHeight * (deck.width / deck.height)).coerceAtLeast(120.dp)
            val slideWidth = fitted * zoom
            val slideHeight = slideWidth * (deck.height / deck.width)
            val fittedPx = fitted.value * density
            val viewWidth = constraints.maxWidth
            fun maxPan(zoom: Float) = (fittedPx * zoom - viewWidth).coerceAtLeast(0f)

            LaunchedEffect(Unit) {
                initial?.let { list.scrollToItem(it.page, (it.y * slideHeight.value * density).roundToInt()) }
                snapshotFlow { list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset }
                    .debounce(300)
                    .collect { (slide, offset) ->
                        val height = list.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: return@collect
                        onPositionChange(ReadingPosition(slide, 0f, offset.toFloat() / height))
                    }
            }

            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxHeight()
                    .pinchZoom { change, center ->
                        // Lo que está entre los dedos se queda en su sitio. Puede haber varios gestos antes
                        // de volver a colocar la lista: se parte siempre de lo último que se colocó.
                        val old = zoom
                        zoom = (old * change).coerceIn(1f, MAX_ZOOM)
                        pan = ((pan + center.x) * zoom / old - center.x).coerceIn(0f, maxPan(zoom))
                        val layout = list.layoutInfo
                        val y = center.y + layout.viewportStartOffset
                        layout.visibleItemsInfo.lastOrNull { it.offset <= y }?.let {
                            val height = fittedPx * zoom * (deck.height / deck.width)
                            list.requestScrollToItem(it.index, ((y - it.offset) / it.size * height - y).roundToInt())
                        }
                    }
                    .scrollable(
                        rememberScrollableState { delta ->
                            val moved = (pan - delta).coerceIn(0f, maxPan(zoom))
                            (pan - moved).also { pan = moved }
                        },
                        Orientation.Horizontal,
                    )
                    .layout { measurable, limits ->
                        val width = maxOf((fittedPx * zoom).roundToInt(), limits.maxWidth)
                        val list = measurable.measure(limits.copy(minWidth = width, maxWidth = width))
                        layout(limits.maxWidth, list.height) { list.place(-pan.coerceAtMost(maxPan(zoom)).roundToInt(), 0) }
                    },
                verticalArrangement = Arrangement.spacedBy(GAP),
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(vertical = GAP),
            ) {
                itemsIndexed(deck.slides) { index, _ ->
                    SlideView(session, index, images, matches.orEmpty().filter { it.slide == index }, currentMatch, slideWidth, slideHeight, zoomed = zoom > 1f)
                }
            }
        }
    }
}

/** La primera diapositiva que se ve al menos a medias; al llegar al final, la última. */
private fun LazyListState.currentItem(): Int {
    val items = layoutInfo.visibleItemsInfo
    val item = if (canScrollForward || !canScrollBackward) items.firstOrNull { it.offset + it.size / 2 >= 0 } else items.lastOrNull()
    return item?.index ?: firstVisibleItemIndex
}

@Composable
private fun SlideView(
    session: SlidesSession,
    index: Int,
    images: SlideImages,
    matches: List<SlideMatch>,
    current: SlideMatch?,
    width: Dp,
    height: Dp,
    zoomed: Boolean,
) {
    val deck = session.deck
    val slide = deck.slides[index]
    val missing = stringResource(R.string.slide_graphic_unsupported)
    val painter by produceState<SlidePainter?>(null, slide) {
        value = withContext(Dispatchers.Default) {
            SlidePainter(slide, deck.width, deck.height, images.load(slide.images), missing)
        }
    }
    val description = stringResource(R.string.slide_number, index + 1) + ". " +
        slide.texts.flatMap { it.paras }.map { it.text }.filter { it.isNotBlank() }.joinToString(". ")
    val byPara = remember(matches) { matches.groupBy { it.para } }
    // Como imagen ya pintada se desplaza con fluidez; ampliada ocuparía demasiada memoria.
    val layer = if (zoomed) CompositingStrategy.Auto else CompositingStrategy.Offscreen
    val taps = if (!session.editing) Modifier else Modifier.pointerInput(index) {
        detectTapGestures { point ->
            val box = painter?.boxes?.lastOrNull { it.contains(point.x / size.width * deck.width, point.y / size.height * deck.height) }
            session.tap(box?.let { BoxSpot(index, it.source) })
        }
    }
    Canvas(
        Modifier.size(width, height).graphicsLayer { compositingStrategy = layer }.background(Color.White).clipToBounds()
            .then(taps).semantics { contentDescription = description },
    ) {
        val ready = painter ?: return@Canvas
        drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.scale(size.width / deck.width, size.height / deck.height)
            ready.draw(canvas, byPara, current)
            canvas.restore()
        }
        if (session.editing) ready.boxes.forEach { box ->
            val chosen = session.active == BoxSpot(index, box.source)
            scale(size.width / deck.width, size.height / deck.height, Offset.Zero) {
                rotate(box.rotation, Offset(box.area.centerX(), box.area.centerY())) {
                    val unit = deck.width / size.width * density
                    drawRect(
                        BOX_COLOR.copy(alpha = if (chosen) 1f else 0.7f), Offset(box.area.left, box.area.top), Size(box.area.width(), box.area.height()),
                        style = Stroke(
                            (if (chosen) 2f else 1f) * unit,
                            pathEffect = if (chosen) null else PathEffect.dashPathEffect(floatArrayOf(4f * unit, 4f * unit)),
                        ),
                    )
                }
            }
        }
    }
}

/** Campo para cambiar el texto de la caja tocada, con su formato. */
@Composable
private fun BoxEditor(session: SlidesSession) = Surface {
    Column(Modifier.imePadding().navigationBarsPadding()) {
        val active = session.active
        if (active == null) {
            Text(stringResource(R.string.box_hint), Modifier.fillMaxWidth().padding(16.dp))
            return@Column
        }
        val style = session.style
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            FormatButton("N", R.string.edit_bold, style?.bold == true, SpanStyle(fontWeight = FontWeight.Bold)) { session.format(TextChange(bold = it)) }
            FormatButton("K", R.string.edit_italic, style?.italic == true, SpanStyle(fontStyle = FontStyle.Italic)) { session.format(TextChange(italic = it)) }
            FormatButton("S", R.string.edit_underline, style?.underline == true, SpanStyle(textDecoration = TextDecoration.Underline)) {
                session.format(TextChange(underline = it))
            }
            val size = style?.size ?: 18f
            Menu({ Text(if (size % 1 == 0f) size.toInt().toString() else size.toString()) }, R.string.edit_size) { close ->
                SLIDE_SIZES.forEach { points ->
                    DropdownMenuItem(
                        text = { Text(points.toString(), fontWeight = if (points.toFloat() == size) FontWeight.Bold else null) },
                        onClick = { session.format(TextChange(size = points.toFloat())); close() },
                    )
                }
            }
            Menu({ Icon(painterResource(R.drawable.ic_palette), null) }, R.string.edit_colors) { close ->
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Swatches(SLIDE_COLORS, { it?.let(::rgb) }, style?.color?.and(0xFFFFFF)) { color -> color?.let { session.format(TextChange(color = it)) }; close() }
                }
            }
        }
        val focus = remember { FocusRequester() }
        val label = stringResource(R.string.box_text)
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = session.input,
                onValueChange = session::onInputChange,
                modifier = Modifier.weight(1f).focusRequester(focus).semantics { contentDescription = label },
                isError = session.problem != null,
                supportingText = session.problem?.let { { Text(stringResource(it)) } },
                maxLines = 4,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            )
            IconButton(onClick = { session.commit() }, enabled = !session.busy) {
                Icon(painterResource(R.drawable.ic_check), stringResource(R.string.box_accept))
            }
        }
        LaunchedEffect(active) { focus.requestFocus() }
    }
}

/** Las diapositivas suelen ser claras también con el tema oscuro: el color del tema no se vería. */
private val BOX_COLOR = Color(0xFF1976D2)
private val SLIDE_SIZES = listOf(10, 12, 14, 16, 18, 20, 24, 28, 32, 36, 40, 44, 54, 66)
private val SLIDE_COLORS = listOf<Int?>(0x000000, 0xFFFFFF, 0x7F7F7F, 0xC00000, 0xED7D31, 0x2E7D32, 0x1565C0, 0x7030A0)

/** Imágenes ya descodificadas, hasta una cuarta parte de la memoria de la app. */
private class SlideImages(private val file: PptxFile) {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 4 / 1024).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    fun load(parts: Set<String>): Map<String, Bitmap> = parts.mapNotNull { part ->
        val image = cache.get(part) ?: decode(part)?.also { cache.put(part, it) }
        image?.let { part to it }
    }.toMap()

    fun clear() = cache.evictAll()

    private fun decode(part: String): Bitmap? = try {
        file.media(part)?.let { data ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_SIDE) options.inSampleSize *= 2
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
        }
    } catch (e: Exception) {
        // Cerrar el documento cierra también su archivo.
        Log.w("SlidesScreen", "No se pudo leer una imagen", e)
        null
    } catch (e: OutOfMemoryError) {
        Log.w("SlidesScreen", "Imagen demasiado grande", e)
        null
    }

    private companion object {
        const val MAX_SIDE = 2048
    }
}
