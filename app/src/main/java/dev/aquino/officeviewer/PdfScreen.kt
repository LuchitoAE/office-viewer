package dev.aquino.officeviewer

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.pdf.ExperimentalPdfApi
import androidx.pdf.Highlight
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPoint
import androidx.pdf.PdfRect
import androidx.pdf.compose.PdfViewer
import androidx.pdf.compose.PdfViewerState
import androidx.pdf.compose.rememberPdfViewerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce

// El visor multiplica el color sobre la página: claros y opacos para que el texto se lea.
private const val MATCH_COLOR = 0xFFFFF59D.toInt()
private const val CURRENT_MATCH_COLOR = 0xFFFFB74D.toInt()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPdfApi::class, FlowPreview::class)
@Composable
fun PdfScreen(
    document: PdfDocument,
    name: String,
    lastPosition: () -> ReadingPosition?,
    onPositionChange: (ReadingPosition) -> Unit,
    onOpenOther: () -> Unit,
) {
    val pdfState = rememberPdfViewerState()
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var loaded by remember { mutableStateOf(false) }

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<PdfRect>?>(null) }
    var current by remember { mutableIntStateOf(0) }

    fun step(delta: Int) {
        val count = matches.orEmpty().size
        if (count > 0) current = (current + delta).mod(count)
    }

    BackHandler(enabled = searching) { searching = false }

    LaunchedEffect(loaded) {
        if (!loaded) return@LaunchedEffect
        lastPosition()?.takeIf { it.page < document.pageCount }?.let {
            pdfState.scrollToPosition(PdfPoint(it.page, it.x, it.y))
        }
        snapshotFlow { Triple(pdfState.firstVisiblePage, pdfState.firstVisiblePageOffset, pdfState.zoom) }
            .debounce(300)
            .collect { pdfState.centerPoint(viewport)?.let(onPositionChange) }
    }

    LaunchedEffect(searching, query) {
        matches = null
        if (!searching || query.isBlank()) return@LaunchedEffect
        delay(300)
        val found = document.findText(query)
        val page = pdfState.centerPoint(viewport)?.page ?: 0
        current = found.indexOfFirst { it.pageNum >= page }.coerceAtLeast(0)
        matches = found
    }

    LaunchedEffect(loaded, matches, current) {
        if (!loaded) return@LaunchedEffect
        val found = matches.orEmpty()
        pdfState.setHighlights(
            found.mapIndexed { i, area ->
                Highlight(area, if (i == current) CURRENT_MATCH_COLOR else MATCH_COLOR)
            },
        )
        found.getOrNull(current)?.let {
            pdfState.scrollToPosition(
                PdfPoint(it.pageNum, (it.left + it.right) / 2, (it.top + it.bottom) / 2),
            )
        }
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
            } else {
                TopAppBar(
                    title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    actions = {
                        if (modernPdfRenderer) {
                            IconButton(onClick = { searching = true }) {
                                Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search))
                            }
                        }
                        TextButton(onClick = onOpenOther) { Text(stringResource(R.string.open_other)) }
                    },
                )
            }
        },
    ) { padding ->
        PdfViewer(
            pdfDocument = document,
            state = pdfState,
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
                .fillMaxSize()
                .onSizeChanged { viewport = it },
            onFirstContentLoad = { loaded = true },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    counter: String?,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.search_close))
            }
        },
        title = {
            TextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text(stringResource(R.string.search)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onNext() }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
        },
        actions = {
            if (counter != null) Text(counter, style = MaterialTheme.typography.labelLarge)
            IconButton(onClick = onPrevious) {
                Icon(painterResource(R.drawable.ic_up), stringResource(R.string.search_previous))
            }
            IconButton(onClick = onNext) {
                Icon(painterResource(R.drawable.ic_down), stringResource(R.string.search_next))
            }
        },
    )
}

@OptIn(ExperimentalPdfApi::class)
private fun PdfViewerState.centerPoint(viewport: IntSize): ReadingPosition? =
    visibleOffsetToPdfPoint(Offset(viewport.width / 2f, viewport.height / 2f))
        ?.let { ReadingPosition(it.pageNum, it.x, it.y) }

/** Una coincidencia partida en varias líneas se representa por su primer tramo. */
private suspend fun PdfDocument.findText(query: String): List<PdfRect> = try {
    val byPage = searchDocument(query.trim(), 0 until pageCount)
    (0 until byPage.size()).flatMap { i ->
        byPage.valueAt(i).mapNotNull { match ->
            match.bounds.firstOrNull()?.let { PdfRect(byPage.keyAt(i), it) }
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w("PdfScreen", "Falló la búsqueda", e)
    emptyList()
}
