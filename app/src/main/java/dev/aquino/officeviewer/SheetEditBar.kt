package dev.aquino.officeviewer

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.aquino.officeviewer.xlsx.CellStyle
import dev.aquino.officeviewer.xlsx.FormatChange
import dev.aquino.officeviewer.xlsx.NumberFormat
import dev.aquino.officeviewer.xlsx.Paint
import java.util.Currency
import java.util.Locale

private val FILLS = listOf(null, 0xFFF2CC, 0xFFEB3B, 0xC6E0B4, 0xBDD7EE, 0xF8CBAD, 0xE1BEE7, 0xD9D9D9)

/** La moneda del teléfono y las dos más corrientes: cómo se ve y su formato. */
private fun currencies(locale: Locale): List<Pair<String, String>> {
    val own = runCatching { Currency.getInstance(locale).getSymbol(locale) }.getOrNull()
    return listOfNotNull(own, "$", "€").distinct().map { symbol ->
        "1234,50 $symbol".takeIf { symbol == "€" }.orEmpty().ifEmpty { "$symbol 1234,50" } to
            if (symbol == "€") "#,##0.00 \"€\"" else "\"$symbol\" #,##0.00"
    }
}

/** Formato de las celdas elegidas y sus filas. */
@Composable
internal fun SheetFormatBar(session: ExcelSession) {
    val style = session.format?.style ?: CellStyle()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        FormatButton("N", R.string.edit_bold, style.bold, SpanStyle(fontWeight = FontWeight.Bold)) { session.format(FormatChange(bold = it)) }
        FormatButton("K", R.string.edit_italic, style.italic, SpanStyle(fontStyle = FontStyle.Italic)) { session.format(FormatChange(italic = it)) }
        FormatButton("S", R.string.edit_underline, style.underline, SpanStyle(textDecoration = TextDecoration.Underline)) {
            session.format(FormatChange(underline = it))
        }
        Menu({ Icon(painterResource(R.drawable.ic_palette), null) }, R.string.edit_colors) { close ->
            Column(Modifier.padding(horizontal = 12.dp)) {
                Text(stringResource(R.string.edit_text_color), style = MaterialTheme.typography.labelLarge)
                Swatches(TEXT_COLORS, { it?.let(::rgb) }, style.color) { session.format(FormatChange(color = Paint(it))); close() }
                Text(stringResource(R.string.edit_fill_color), style = MaterialTheme.typography.labelLarge)
                Swatches(FILLS, { it?.let(::rgb) }, style.fill) { session.format(FormatChange(fill = Paint(it))); close() }
            }
        }
        Menu({ Text("1,0 €") }, R.string.number_format) { close ->
            @Composable
            fun option(label: String, code: String, id: Int? = null) =
                DropdownMenuItem(text = { Text(label) }, onClick = { session.format(FormatChange(code = code, codeId = id)); close() })
            val locale = session.workbook.locale
            option(stringResource(R.string.number_general), "General", 0)
            option(stringResource(R.string.number_plain), "#,##0.00", 4)
            currencies(locale).forEach { (label, code) -> option(label, code) }
            option(stringResource(R.string.number_percent), "0%", 9)
            option(stringResource(R.string.number_date), NumberFormat.builtin(14, locale)!!, 14)
            option(stringResource(R.string.number_text), "@", 49)
        }
        val align = when (style.align) {
            CellStyle.Align.CENTER -> ALIGNMENTS[1]
            CellStyle.Align.END -> ALIGNMENTS[2]
            else -> ALIGNMENTS[0]
        }
        Menu({ Icon(painterResource(align.icon), null) }, R.string.edit_align) { close ->
            CellStyle.Align.entries.forEachIndexed { i, side ->
                DropdownMenuItem(
                    text = { Text(stringResource(ALIGNMENTS[i].label), fontWeight = if (side == style.align) FontWeight.Bold else null) },
                    onClick = { session.format(FormatChange(align = side)); close() },
                    leadingIcon = { Icon(painterResource(ALIGNMENTS[i].icon), null) },
                )
            }
        }
        Menu({ Text(stringResource(R.string.rows)) }, R.string.rows) { close ->
            Choice(R.string.rows_above) { session.insertRows(below = false); close() }
            Choice(R.string.rows_below) { session.insertRows(below = true); close() }
            Choice(R.string.rows_delete) { session.deleteRows(); close() }
        }
    }
}
