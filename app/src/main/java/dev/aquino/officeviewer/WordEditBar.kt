package dev.aquino.officeviewer

import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties

private val SIZES = listOf(9, 10, 11, 12, 14, 16, 18, 20, 24, 28, 36, 48)
internal val TEXT_COLORS = listOf(null, 0x000000, 0x7F7F7F, 0xC00000, 0xED7D31, 0x2E7D32, 0x1565C0, 0x7030A0)
private val HIGHLIGHT_NAMES = listOf(null, "yellow", "green", "cyan", "magenta", "lightGray")
private val STYLE_NAMES = listOf(
    R.string.style_normal, R.string.style_title, R.string.style_subtitle,
    R.string.style_heading1, R.string.style_heading2, R.string.style_heading3,
)
private val TABLES = listOf(2 to 2, 3 to 2, 3 to 3, 4 to 4, 6 to 3)

internal class AlignOption(val value: String, @param:StringRes val label: Int, @param:DrawableRes val icon: Int)

internal val ALIGNMENTS = listOf(
    AlignOption("left", R.string.align_left, R.drawable.ic_align_left),
    AlignOption("center", R.string.align_center, R.drawable.ic_align_center),
    AlignOption("right", R.string.align_right, R.drawable.ic_align_right),
    AlignOption("both", R.string.align_justify, R.drawable.ic_align_justify),
)

@Composable
fun EditBar(session: WordSession) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding().heightIn(min = 56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (session.activeId == null) {
                Text(stringResource(R.string.edit_hint), Modifier.weight(1f).padding(horizontal = 12.dp))
            } else {
                // Deslizable: caben más o menos botones según el teléfono.
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                    FormatButtons(session)
                }
            }
        }
    }
}

@Composable
private fun FormatButtons(session: WordSession) {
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
    Menu({ Text(stringResource(STYLE_NAMES[session.paragraphStyle])) }, R.string.edit_style) { close ->
        STYLE_NAMES.forEachIndexed { i, name ->
            Choice(name, i == session.paragraphStyle) { session.paragraphStyle(i); close() }
        }
    }
    val size = style.size ?: session.content.baseSize
    Menu({ Text(if (size % 1 == 0f) size.toInt().toString() else size.toString()) }, R.string.edit_size) { close ->
        SIZES.forEach { points ->
            DropdownMenuItem(
                text = { Text(points.toString(), fontWeight = if (points.toFloat() == size) FontWeight.Bold else null) },
                onClick = { session.format { it.copy(size = points.toFloat()) }; close() },
            )
        }
    }
    Menu({ Icon(painterResource(R.drawable.ic_palette), null) }, R.string.edit_colors) { close ->
        Column(Modifier.padding(horizontal = 12.dp)) {
            Text(stringResource(R.string.edit_text_color), style = MaterialTheme.typography.labelLarge)
            Swatches(TEXT_COLORS, { it?.let(::rgb) }, style.color) { color -> session.format { it.copy(color = color) }; close() }
            Text(stringResource(R.string.edit_highlight), style = MaterialTheme.typography.labelLarge)
            Swatches(HIGHLIGHT_NAMES, { HIGHLIGHTS[it] }, style.highlight) { name -> session.format { it.copy(highlight = name) }; close() }
        }
    }
    val alignment = ALIGNMENTS.find { it.value == session.align } ?: ALIGNMENTS[0]
    Menu({ Icon(painterResource(alignment.icon), null) }, R.string.edit_align) { close ->
        ALIGNMENTS.forEach { option ->
            DropdownMenuItem(
                text = { Text(stringResource(option.label), fontWeight = if (option === alignment) FontWeight.Bold else null) },
                onClick = { session.align(option.value); close() },
                leadingIcon = { Icon(painterResource(option.icon), null) },
            )
        }
    }
    IconToggleButton(session.bullets == true, { session.toggleList(bullet = true) }) {
        Icon(painterResource(R.drawable.ic_list), stringResource(R.string.edit_bullets))
    }
    IconToggleButton(session.bullets == false, { session.toggleList(bullet = false) }) {
        Icon(painterResource(R.drawable.ic_numbers), stringResource(R.string.edit_numbers))
    }
    if (session.bullets != null) {
        IconButton(onClick = { session.indent(1) }) { Icon(painterResource(R.drawable.ic_indent), stringResource(R.string.list_deeper)) }
        IconButton(onClick = { session.indent(-1) }) { Icon(painterResource(R.drawable.ic_outdent), stringResource(R.string.list_shallower)) }
    }
    Menu({ Icon(painterResource(R.drawable.ic_table), null) }, R.string.edit_table) { close ->
        if (session.inTable) {
            Choice(R.string.table_row_above) { session.addRow(below = false); close() }
            Choice(R.string.table_row_below) { session.addRow(below = true); close() }
            Choice(R.string.table_delete_row) { session.deleteRow(); close() }
            Choice(R.string.table_delete) { session.deleteTable(); close() }
        } else {
            TABLES.forEach { (rows, columns) ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.table_insert, rows, columns)) },
                    onClick = { session.insertTable(rows, columns); close() },
                )
            }
        }
    }
    FormatButton("ab", R.string.edit_strike, style.strike == true, SpanStyle(textDecoration = TextDecoration.LineThrough)) { on ->
        session.format { it.copy(strike = on) }
    }
}

@Composable
internal fun Menu(label: @Composable () -> Unit, @StringRes description: Int, items: @Composable (close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val name = stringResource(description)
    Box {
        TextButton(onClick = { open = !open }, Modifier.semantics { contentDescription = name }) { label() }
        // Sin foco, para que el teclado y la selección sigan como estaban.
        DropdownMenu(open, { open = false }, properties = PopupProperties(focusable = false)) { items { open = false } }
    }
}

@Composable
internal fun Choice(@StringRes label: Int, selected: Boolean = false, onClick: () -> Unit) =
    DropdownMenuItem(text = { Text(stringResource(label), fontWeight = if (selected) FontWeight.Bold else null) }, onClick = onClick)

/** Muestras de color; null quita el color. */
@Composable
internal fun <T> Swatches(options: List<T>, shown: (T) -> Color?, current: T, onPick: (T) -> Unit) {
    val none = stringResource(R.string.edit_no_color)
    Row(Modifier.padding(bottom = 8.dp)) {
        options.forEachIndexed { i, option ->
            val label = if (option == null) none else stringResource(R.string.mark_color, if (options[0] == null) i else i + 1)
            val outline = MaterialTheme.colorScheme.run { if (option == current) onSurface else outlineVariant }
            Box(
                Modifier.size(38.dp).clip(CircleShape).selectable(option == current) { onPick(option) }
                    .semantics { contentDescription = label }.padding(5.dp)
                    .border(if (option == current) 3.dp else 1.dp, outline, CircleShape)
                    .background(shown(option) ?: Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (option == null) Icon(painterResource(R.drawable.ic_close), null, Modifier.size(16.dp))
            }
        }
    }
}

@Composable
internal fun FormatButton(letter: String, @StringRes label: Int, on: Boolean, style: SpanStyle, onChange: (Boolean) -> Unit) {
    val description = stringResource(label)
    IconToggleButton(on, onChange, Modifier.semantics { contentDescription = description }) {
        Text(
            buildAnnotatedString { withStyle(style) { append(letter) } },
            Modifier.clearAndSetSemantics {},
            fontSize = 20.sp,
        )
    }
}

/** Busca un texto en todo el documento y lo cambia por otro. */
@Composable
fun ReplaceDialog(session: WordSession, onClose: () -> Unit) {
    var find by rememberSaveable { mutableStateOf("") }
    var with by rememberSaveable { mutableStateOf("") }
    val context = LocalContext.current
    val resources = LocalResources.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.replace)) },
        text = {
            Column {
                OutlinedTextField(find, { find = it }, label = { Text(stringResource(R.string.replace_find)) }, singleLine = true)
                OutlinedTextField(with, { with = it }, label = { Text(stringResource(R.string.replace_with)) }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val count = session.replaceAll(find, with)
                    Toast.makeText(context, resources.getQuantityString(R.plurals.replaced, count, count), Toast.LENGTH_SHORT).show()
                    if (count > 0) onClose()
                },
                enabled = find.isNotEmpty(),
            ) { Text(stringResource(R.string.replace_all)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } },
    )
}
