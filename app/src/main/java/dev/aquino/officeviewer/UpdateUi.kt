package dev.aquino.officeviewer

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

/** Línea bajo el botón principal: versión instalada y estado de la actualización. */
@Composable
fun UpdateFooter(state: UpdateState, onCheck: () -> Unit) {
    val busy = state is UpdateState.Checking || state is UpdateState.Downloading ||
        state is UpdateState.Installing
    TextButton(onClick = onCheck, enabled = !busy) {
        Text(
            when (state) {
                UpdateState.Checking -> stringResource(R.string.update_checking)
                UpdateState.UpToDate -> stringResource(R.string.update_none, BuildConfig.VERSION_NAME)
                UpdateState.Failed -> stringResource(R.string.update_failed)
                UpdateState.Installing -> stringResource(R.string.update_installing)
                is UpdateState.Downloading ->
                    stringResource(R.string.update_downloading, (state.progress * 100).toInt())
                UpdateState.Idle, is UpdateState.Available ->
                    stringResource(R.string.update_check, BuildConfig.VERSION_NAME)
            },
        )
    }
}

@Composable
fun UpdateDialog(release: Release, onInstall: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.update_title, release.version)) },
        text = { Text(release.notes, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = onInstall) { Text(stringResource(R.string.update_install)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.update_later)) }
        },
    )
}
