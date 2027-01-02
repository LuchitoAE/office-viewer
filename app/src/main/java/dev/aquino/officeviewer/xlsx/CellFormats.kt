package dev.aquino.officeviewer.xlsx

/** Un color, o ninguno: sin relleno, o el color de letra normal. */
data class Paint(val rgb: Int?)

/** Lo que se cambia del formato de una celda; lo que es null se queda como estaba. */
data class FormatChange(
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val color: Paint? = null,
    val fill: Paint? = null,
    val align: CellStyle.Align? = null,
    /** Formato numérico; [codeId] es su número si es uno de los que trae Excel. */
    val code: String? = null,
    val codeId: Int? = null,
) {
    val isFont get() = bold != null || italic != null || underline != null || color != null

    infix fun then(next: FormatChange) = FormatChange(
        next.bold ?: bold, next.italic ?: italic, next.underline ?: underline, next.color ?: color, next.fill ?: fill,
        next.align ?: align, next.code ?: code, if (next.code != null) next.codeId else codeId,
    )

    fun on(style: CellStyle) = style.copy(
        bold = bold ?: style.bold, italic = italic ?: style.italic, underline = underline ?: style.underline,
        color = if (color != null) color.rgb else style.color, fill = if (fill != null) fill.rgb else style.fill,
        align = align ?: style.align,
    )
}

/** Formato que no estaba en el archivo: el original número [base] con un cambio. */
data class AddedFormat(val base: Int, val change: FormatChange)

/** Orden en que van las listas dentro de `styles.xml`. */
private val LISTS = listOf("numFmts", "fonts", "fills", "borders", "cellStyleXfs", "cellXfs")

private val FONT_ORDER = listOf(
    "b", "i", "strike", "condense", "extend", "outline", "shadow", "u", "vertAlign", "sz", "color", "name", "family", "charset", "scheme",
)

internal fun children(xml: String, parent: Tag): List<String> {
    if (parent.empty) return emptyList()
    val out = ArrayList<String>()
    var at = parent.end
    while (true) {
        val tag = nextTag(xml, at) ?: return out
        if (tag.closing) return out
        at = elementEnd(xml, tag)
        out += xml.substring(tag.start, at)
    }
}

internal fun addFormats(styles: String, added: List<AddedFormat>): String {
    var xml = styles
    val formats = find(xml, "cellXfs") ?: error("Sin formatos")
    val prefix = formats.prefix
    val originals = children(xml, formats)
    fun list(name: String) = find(xml, name)?.let { children(xml, it) }.orEmpty()

    // Los números propios empiezan en 164.
    val used = Regex("numFmtId\\s*=\\s*[\"'](\\d+)").findAll(xml).maxOfOrNull { it.groupValues[1].toInt() } ?: 0
    val codes = added.mapNotNull { it.change.code.takeIf { _ -> it.change.codeId == null } }.distinct()
        .withIndex().associate { (i, code) -> code to maxOf(used + 1, 164) + i }

    val oldFonts = list("fonts")
    val fonts = oldFonts.ifEmpty { listOf("<${prefix}font/>") }.toMutableList()
    val oldFills = list("fills")
    // Excel reserva los dos primeros.
    val fills = oldFills.toMutableList()
    listOf("none", "gray125").drop(fills.size).forEach { fills += "<${prefix}fill><${prefix}patternFill patternType=\"$it\"/></${prefix}fill>" }
    fun MutableList<String>.place(item: String) = indexOf(item).takeIf { it >= 0 } ?: size.also { add(item) }

    val new = added.map { (base, change) ->
        val original = originals.getOrNull(base) ?: "<${prefix}xf/>"
        val open = nextTag(original, 0)!!
        var tag = open.text
        fun set(key: String, value: Int, apply: String) { tag = withAttribute(withAttribute(tag, key, "$value"), apply, "1") }
        if (change.code != null) set("numFmtId", change.codeId ?: codes.getValue(change.code), "applyNumberFormat")
        if (change.isFont) {
            val font = fonts.getOrNull(open.attribute("fontId")?.toIntOrNull() ?: 0) ?: "<${prefix}font/>"
            set("fontId", fonts.place(changedFont(font, prefix, change)), "applyFont")
        }
        if (change.fill != null) {
            val fill = change.fill.rgb?.let {
                fills.place(
                    "<${prefix}fill><${prefix}patternFill patternType=\"solid\"><${prefix}fgColor rgb=\"${argb(it)}\"/>" +
                        "<${prefix}bgColor indexed=\"64\"/></${prefix}patternFill></${prefix}fill>",
                )
            }
            set("fillId", fill ?: 0, "applyFill")
        }
        var inside = children(original, open)
        if (change.align != null) {
            tag = withAttribute(tag, "applyAlignment", "1")
            val side = when (change.align) {
                CellStyle.Align.START -> "left"
                CellStyle.Align.CENTER -> "center"
                CellStyle.Align.END -> "right"
            }
            val old = inside.firstOrNull { nextTag(it, 0)!!.local == "alignment" }
            inside = listOf(withAttribute(old ?: "<${prefix}alignment/>", "horizontal", side)) + inside.filter { it !== old }
        }
        if (inside.isEmpty()) tag.removeSuffix("/>").removeSuffix(">").trimEnd() + "/>"
        else tag.removeSuffix("/>").removeSuffix(">") + ">" + inside.joinToString("") + "</${open.name}>"
    }

    fun replaceList(name: String, items: List<String>) {
        val old = find(xml, name)
        val head = old?.text?.removeSuffix("/>")?.removeSuffix(">")?.plus(">") ?: "<$prefix$name>"
        val text = withAttribute(head, "count", "${items.size}") + items.joinToString("") + "</${old?.name ?: "$prefix$name"}>"
        if (old != null) {
            xml = xml.replaceRange(old.start, elementEnd(xml, old), text)
        } else {
            val next = LISTS.drop(LISTS.indexOf(name) + 1).firstNotNullOf { find(xml, it) }
            xml = xml.substring(0, next.start) + text + xml.substring(next.start)
        }
    }
    replaceList("cellXfs", originals + new)
    if (fills.size > oldFills.size) replaceList("fills", fills)
    if (fonts.size > oldFonts.size) replaceList("fonts", fonts)
    if (codes.isNotEmpty()) {
        replaceList("numFmts", list("numFmts") + codes.map { (code, id) -> "<${prefix}numFmt numFmtId=\"$id\" formatCode=\"${escape(code, true)}\"/>" })
    }
    return xml
}

private fun argb(rgb: Int) = "FF%06X".format(java.util.Locale.ROOT, rgb and 0xFFFFFF)

private fun changedFont(font: String, prefix: String, change: FormatChange): String {
    val parts = children(font, nextTag(font, 0)!!).associateByTo(LinkedHashMap()) { nextTag(it, 0)!!.local }
    fun flag(name: String, on: Boolean?) {
        if (on == true) parts[name] = "<$prefix$name/>" else if (on == false) parts.remove(name)
    }
    flag("b", change.bold)
    flag("i", change.italic)
    flag("u", change.underline)
    if (change.color != null) {
        parts.remove("color")
        change.color.rgb?.let { parts["color"] = "<${prefix}color rgb=\"${argb(it)}\"/>" }
    }
    val order = parts.keys.sortedBy { FONT_ORDER.indexOf(it).let { at -> if (at < 0) FONT_ORDER.size else at } }
    return "<${prefix}font>" + order.joinToString("") { parts.getValue(it) } + "</${prefix}font>"
}
