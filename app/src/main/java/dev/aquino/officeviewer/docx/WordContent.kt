package dev.aquino.officeviewer.docx

import org.w3c.dom.Element

/** Un elemento de la lista que se muestra. Las tablas van fila a fila para no dibujarlas enteras. */
sealed interface WordItem {
    /** Identifica el elemento aunque se edite. */
    val key: Long

    data class Paragraph(val para: Para) : WordItem {
        override val key get() = para.id
    }

    data class Row(val table: Block.T, val index: Int, val bordered: Boolean, override val key: Long) : WordItem {
        val tableKey: Long get() = keyOf(table, 0)
    }

    companion object {
        /** Las filas sin párrafos no tienen identificador propio: se usa uno negativo por posición. */
        fun keyOf(table: Block.T, row: Int): Long =
            table.rows[row].firstNotNullOfOrNull { it.paras.firstOrNull() }?.id
                ?: -(System.identityHashCode(table).toLong() * 100_000 + row + 1)
    }
}

/** Una parte de un párrafo: texto (con su rango en [Para.text]) u objeto suelto. */
sealed interface Segment {
    data class Text(val start: Int, val end: Int) : Segment
    data class Picture(val run: Run) : Segment
    data class TextBox(val text: String) : Segment
    data class Formula(val text: String) : Segment
    data object Unsupported : Segment
}

data class WordMatch(val item: Int, val paraId: Long, val range: IntRange)

/** Documento de Word listo para mostrar: lo costoso se calcula al abrirlo, fuera del hilo de UI. */
class WordContent(val doc: DocxDoc, private val body: DocBody = doc.body) {
    val items: List<WordItem> = body.blocks.flatMap { block ->
        when (block) {
            is Block.P -> listOf(WordItem.Paragraph(block.para))
            is Block.T -> {
                val bordered = DocLayout.bordered(block, doc.styles)
                block.rows.indices.map { WordItem.Row(block, it, bordered, WordItem.keyOf(block, it)) }
            }
        }
    }

    /** Viñeta o número de cada párrafo de lista. */
    val labels: Map<Long, String> = doc.numbering.labels(body.paragraphs, doc.styles)

    /** Tamaño del texto normal en puntos; la pantalla lo usa como referencia de escala. */
    val baseSize: Float = doc.styles.paraRun(null).size ?: doc.styles.baseSize

    fun find(paraId: Long): Para? = body.find(paraId)

    fun find(query: String): List<WordMatch> {
        val wanted = query.trim()
        if (wanted.isEmpty()) return emptyList()
        return items.flatMapIndexed { index, item ->
            val paras = when (item) {
                is WordItem.Paragraph -> listOf(item.para)
                is WordItem.Row -> item.table.rows[item.index].flatMap { it.paras }
            }
            paras.flatMap { para ->
                generateSequence(para.text.indexOf(wanted, ignoreCase = true).takeIf { it >= 0 }) { from ->
                    para.text.indexOf(wanted, from + wanted.length, ignoreCase = true).takeIf { it >= 0 }
                }.map { WordMatch(index, para.id, it until it + wanted.length) }
            }
        }
    }
}

fun Para.segments(): List<Segment> {
    val out = ArrayList<Segment>()
    var textStart = 0
    var position = 0
    for (run in runs) {
        val end = position + run.text.length
        val shown = run.obj?.let { shownObject(run, it) }
        if (shown != null) {
            if (position > textStart) out += Segment.Text(textStart, position)
            out += shown
            textStart = end
        }
        position = end
    }
    // Un párrafo vacío también ocupa una línea.
    if (position > textStart || out.isEmpty()) out += Segment.Text(textStart, position)
    return out
}

/** Null si el objeto no se ve (códigos de campo, saltos de página, marcas). */
private fun shownObject(run: Run, obj: Element): Segment? {
    if (run.image != null) return Segment.Picture(run)
    // Word guarda los cuadros de texto dos veces (formato nuevo y antiguo): basta el primero.
    obj.descendants("txbxContent").firstOrNull()?.let { box ->
        val text = box.descendants("p").joinToString("\n") { it.plainText() }.trim()
        return if (text.isEmpty()) null else Segment.TextBox(text)
    }
    if (obj.localName == "oMath" || obj.localName == "oMathPara") {
        return obj.plainText().takeIf { it.isNotBlank() }?.let { Segment.Formula(it) }
    }
    return if (obj.descendants("graphicData").isNotEmpty()) Segment.Unsupported else null
}

private fun Element.plainText() = descendants("t").joinToString("") { it.textContent }
