package dev.aquino.officeviewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.activity.compose.BackHandler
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
import dev.aquino.officeviewer.pptx.Deck
import dev.aquino.officeviewer.pptx.SlideMatch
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
    deck: Deck,
    name: String,
    lastPosition: () -> ReadingPosition?,
    onPositionChange: (ReadingPosition) -> Unit,
    onOpenOther: () -> Unit,
) {
    val initial = remember { lastPosition()?.takeIf { it.page < deck.slides.size } }
    val list = rememberLazyListState(initial?.page ?: 0)
    // Desplazamiento hacia los lados, en píxeles, cuando está ampliada.
    var pan by rememberSaveable { mutableFloatStateOf(0f) }
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    val images = remember { SlideImages(deck) }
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
            } else {
                TopAppBar(
                    title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    actions = {
                        Text("${shown + 1}/${deck.slides.size}", style = MaterialTheme.typography.labelLarge)
                        IconButton(onClick = { searching = true }) {
                            Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search))
                        }
                        TextButton(onClick = onOpenOther) { Text(stringResource(R.string.open_other)) }
                    },
                )
            }
        },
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
                    SlideView(deck, index, images, matches.orEmpty().filter { it.slide == index }, currentMatch, slideWidth, slideHeight, zoomed = zoom > 1f)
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
    deck: Deck,
    index: Int,
    images: SlideImages,
    matches: List<SlideMatch>,
    current: SlideMatch?,
    width: Dp,
    height: Dp,
    zoomed: Boolean,
) {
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
    Canvas(Modifier.size(width, height).graphicsLayer { compositingStrategy = layer }.background(Color.White).clipToBounds().semantics { contentDescription = description }) {
        val ready = painter ?: return@Canvas
        drawIntoCanvas {
            val canvas = it.nativeCanvas
            canvas.save()
            canvas.scale(size.width / deck.width, size.height / deck.height)
            ready.draw(canvas, byPara, current)
            canvas.restore()
        }
    }
}

/** Imágenes ya descodificadas, hasta una cuarta parte de la memoria de la app. */
private class SlideImages(private val deck: Deck) {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 4 / 1024).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    fun load(parts: Set<String>): Map<String, Bitmap> = parts.mapNotNull { part ->
        val image = cache.get(part) ?: decode(part)?.also { cache.put(part, it) }
        image?.let { part to it }
    }.toMap()

    fun clear() = cache.evictAll()

    private fun decode(part: String): Bitmap? = try {
        deck.media(part)?.let { data ->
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
