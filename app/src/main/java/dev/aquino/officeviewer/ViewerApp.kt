package dev.aquino.officeviewer

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri

@Composable
fun ViewerApp(viewModel: ViewerViewModel, updates: UpdateViewModel) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.open(it) }
    }
    val pickDocument = { picker.launch(DocumentType.entries.flatMap { listOfNotNull(it.mime, it.oldMime) }.toTypedArray()) }
    val state = viewModel.state

    BackHandler(enabled = state != ViewerState.Empty) { viewModel.close() }

    AppTheme {
        if (state is ViewerState.Ready) {
            key(state.document) {
                val lastPosition = { viewModel.lastPosition(state.uri) }
                val savePosition = { position: ReadingPosition -> viewModel.savePosition(state.uri, position) }
                when (val document = state.document) {
                    is OpenDocument.Pdf ->
                        PdfScreen(
                            document = document.pdf,
                            marks = document.marks,
                            name = state.name,
                            lastPosition = lastPosition,
                            onPositionChange = savePosition,
                            onOpenOther = pickDocument,
                            onSave = { viewModel.savePdf(document, it) },
                        )
                    is OpenDocument.Word ->
                        WordScreen(
                            session = document.session,
                            name = state.name,
                            lastPosition = lastPosition,
                            onPositionChange = savePosition,
                            onOpenOther = pickDocument,
                            onSave = { viewModel.saveWord(document, it) },
                        )
                    is OpenDocument.Excel ->
                        SheetScreen(
                            session = document.session,
                            name = state.name,
                            lastPosition = lastPosition,
                            onPositionChange = savePosition,
                            onOpenOther = pickDocument,
                            onSave = { viewModel.saveExcel(document, it) },
                        )
                    is OpenDocument.PowerPoint ->
                        SlidesScreen(
                            session = document.session,
                            name = state.name,
                            lastPosition = lastPosition,
                            onPositionChange = savePosition,
                            onOpenOther = pickDocument,
                            onSave = { viewModel.savePowerPoint(document, it) },
                        )
                }
            }
        } else {
            HomeScreen(
                recents = viewModel.recents,
                loading = state == ViewerState.Loading,
                error = (state as? ViewerState.Failed)?.message,
                onPick = pickDocument,
                onOpen = { viewModel.open(it.uri.toUri()) },
                onForget = viewModel::forget,
                updateFooter = { UpdateFooter(updates.state, onCheck = { updates.check() }) },
            )
            (updates.state as? UpdateState.Available)?.let {
                UpdateDialog(it.release, { updates.install(it.release) }, updates::dismiss)
            }
        }
        if (viewModel.pendingExit != null) {
            AlertDialog(
                onDismissRequest = viewModel::keepEditing,
                title = { Text(stringResource(R.string.unsaved_title)) },
                text = { Text(stringResource(R.string.unsaved_text)) },
                confirmButton = {
                    TextButton(onClick = viewModel::keepEditing) { Text(stringResource(R.string.unsaved_stay)) }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::discardChanges) { Text(stringResource(R.string.unsaved_discard)) }
                },
            )
        }
        viewModel.recoverable?.let { draft ->
            AlertDialog(
                onDismissRequest = {},
                title = { Text(stringResource(R.string.recover_title)) },
                text = { Text(stringResource(R.string.recover_text, draft.name)) },
                confirmButton = {
                    TextButton(onClick = viewModel::recover) { Text(stringResource(R.string.recover_yes)) }
                },
                dismissButton = {
                    TextButton(onClick = viewModel::forgetDraft) { Text(stringResource(R.string.unsaved_discard)) }
                },
            )
        }
        if (state is ViewerState.NeedsPassword) {
            PasswordDialog(
                wrongPassword = state.wrongPassword,
                onSubmit = { viewModel.open(state.uri, it, state.draft) },
                onCancel = viewModel::close,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeScreen(
    recents: List<Recent>,
    loading: Boolean,
    @StringRes error: Int?,
    onPick: () -> Unit,
    onOpen: (Recent) -> Unit,
    onForget: (Recent) -> Unit,
    updateFooter: @Composable () -> Unit,
) {
    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) },
        bottomBar = {
            Column(
                modifier = Modifier.navigationBarsPadding().padding(16.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.open_document))
                }
                updateFooter()
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error != null) {
                Text(
                    stringResource(error),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (recents.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(R.string.home_hint),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn {
                    item {
                        Text(
                            stringResource(R.string.recents),
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    items(recents, key = { it.uri }) { recent ->
                        RecentRow(recent, onOpen = { onOpen(recent) }, onForget = { onForget(recent) })
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentRow(recent: Recent, onOpen: () -> Unit, onForget: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
            Text(recent.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                text = when (recent.type) {
                    DocumentType.PDF -> recent.position
                        ?.let { stringResource(R.string.recent_pdf_page, it.page + 1) }
                        ?: stringResource(R.string.recent_pdf)
                    DocumentType.WORD -> stringResource(R.string.recent_word)
                    DocumentType.EXCEL -> stringResource(R.string.recent_excel)
                    DocumentType.POWERPOINT -> stringResource(R.string.recent_powerpoint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onForget) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.forget, recent.name))
        }
    }
}

@Composable
private fun PasswordDialog(wrongPassword: Boolean, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.password_title)) },
        text = {
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text(stringResource(R.string.password_label)) },
                singleLine = true,
                isError = wrongPassword,
                supportingText = if (wrongPassword) {
                    { Text(stringResource(R.string.password_wrong)) }
                } else null,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(password) }, enabled = password.isNotEmpty()) {
                Text(stringResource(R.string.open))
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}
