package dev.aquino.officeviewer.xlsx

/*
 * Cambios en un XML como texto, para dejar letra por letra todo lo que no se toca.
 */

internal fun decode(bytes: ByteArray): String = when {
    bytes.size > 1 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
    bytes.size > 1 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
    else -> {
        val start = if (bytes.size > 2 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte()) 3 else 0
        val declared = Regex("^<\\?xml[^>]*encoding=[\"']([^\"']+)").find(String(bytes, start, minOf(200, bytes.size - start), Charsets.ISO_8859_1))
        String(bytes, start, bytes.size - start, declared?.let { charset(it.groupValues[1]) } ?: Charsets.UTF_8)
    }
}.let { text ->
    // Se escribe siempre en UTF-8.
    ENCODING.find(text)?.let { text.replaceRange(it.groups[1]!!.range, "UTF-8") } ?: text
}

private val ENCODING = Regex("^<\\?xml[^>]*encoding=[\"']([^\"']+)")

internal class Tag(val start: Int, val end: Int, val name: String, val closing: Boolean, val empty: Boolean, private val xml: String) {
    val local get() = name.substringAfterLast(':')
    val prefix get() = name.substringBeforeLast(':', "").let { if (it.isEmpty()) "" else "$it:" }
    val text get() = xml.substring(start, end)
    fun attribute(key: String) = attributeRange(text, key)?.let { text.substring(it.value) }
}

/** [whole] es el atributo con el espacio de delante; [value], lo que va entre comillas. */
internal class AttributeRange(val whole: IntRange, val value: IntRange)

/** Sin expresiones regulares: una hoja grande tiene cientos de miles de etiquetas. */
internal fun attributeRange(tag: String, key: String): AttributeRange? {
    var i = 1
    while (i < tag.length && !tag[i].isWhitespace()) i++
    while (true) {
        val before = i
        while (i < tag.length && tag[i].isWhitespace()) i++
        val start = i
        while (i < tag.length && tag[i] != '=' && tag[i] != '>' && tag[i] != '/' && !tag[i].isWhitespace()) i++
        val end = i
        while (i < tag.length && tag[i].isWhitespace()) i++
        if (i >= tag.length || tag[i] != '=') return null
        i++
        while (i < tag.length && tag[i].isWhitespace()) i++
        val quote = tag.getOrNull(i)?.takeIf { it == '"' || it == '\'' } ?: return null
        val close = tag.indexOf(quote, i + 1)
        if (close < 0) return null
        if (end - start == key.length && tag.startsWith(key, start)) return AttributeRange(before..close, i + 1 until close)
        i = close + 1
    }
}

/** La etiqueta siguiente a [from], saltando comentarios, instrucciones y CDATA. */
internal fun nextTag(xml: String, from: Int): Tag? {
    var i = from
    while (true) {
        i = xml.indexOf('<', i)
        if (i < 0) return null
        fun skip(end: String) = xml.indexOf(end, i).let { if (it < 0) xml.length else it + end.length }
        when {
            xml.startsWith("<!--", i) -> { i = skip("-->"); continue }
            xml.startsWith("<![CDATA[", i) -> { i = skip("]]>"); continue }
            xml.startsWith("<?", i) || xml.startsWith("<!", i) -> { i = skip(">"); continue }
        }
        var end = i + 1
        var quote = ' '
        while (end < xml.length) {
            val c = xml[end]
            if (quote != ' ') { if (c == quote) quote = ' ' } else if (c == '"' || c == '\'') quote = c else if (c == '>') break
            end++
        }
        check(end < xml.length) { "XML cortado" }
        val closing = xml[i + 1] == '/'
        val nameStart = if (closing) i + 2 else i + 1
        var nameEnd = nameStart
        while (xml[nameEnd] != '>' && xml[nameEnd] != '/' && !xml[nameEnd].isWhitespace()) nameEnd++
        return Tag(i, end + 1, xml.substring(nameStart, nameEnd), closing, xml[end - 1] == '/', xml)
    }
}

/** Dónde acaba el elemento que abre [open]. */
internal fun elementEnd(xml: String, open: Tag): Int {
    if (open.empty) return open.end
    var depth = 1
    var at = open.end
    while (true) {
        val tag = nextTag(xml, at) ?: error("XML cortado")
        at = tag.end
        if (tag.name == open.name) { if (tag.closing) depth-- else if (!tag.empty) depth++ }
        if (depth == 0) return at
    }
}

internal fun find(xml: String, local: String, from: Int = 0): Tag? =
    generateSequence(nextTag(xml, from)) { nextTag(xml, it.end) }.find { !it.closing && it.local == local }

internal fun dropTags(xml: String, local: String, drop: (String) -> Boolean): String {
    val out = StringBuilder()
    var copied = 0
    var at = 0
    while (true) {
        val tag = nextTag(xml, at) ?: break
        at = tag.end
        if (!tag.closing && tag.local == local && drop(tag.text)) {
            out.append(xml, copied, tag.start)
            copied = elementEnd(xml, tag)
            at = copied
        }
    }
    return out.append(xml, copied, xml.length).toString()
}

/** [value] va tal cual: si trae caracteres especiales, hay que pasarlo antes por [escape]. */
internal fun withAttribute(tag: String, key: String, value: String): String {
    attributeRange(tag, key)?.let { return tag.replaceRange(it.value, value) }
    var name = 1
    while (!tag[name].isWhitespace() && tag[name] != '/' && tag[name] != '>') name++
    return tag.substring(0, name) + " $key=\"$value\"" + tag.substring(name)
}

internal fun withoutAttribute(tag: String, key: String) = attributeRange(tag, key)?.let { tag.removeRange(it.whole) } ?: tag

internal fun escape(text: String, attribute: Boolean = false): String = buildString {
    text.forEachIndexed { i, c ->
        when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' && attribute -> append("&quot;")
            c == '\r' -> append("&#13;")
            // XML no admite otros caracteres de control ni medios caracteres sueltos.
            c < ' ' && c != '\n' && c != '\t' || c == '\uFFFE' || c == '\uFFFF' -> Unit
            c.isHighSurrogate() && text.getOrNull(i + 1)?.isLowSurrogate() != true -> Unit
            c.isLowSurrogate() && text.getOrNull(i - 1)?.isHighSurrogate() != true -> Unit
            else -> append(c)
        }
    }
}

/** Como la leería un lector de XML, que también unifica los saltos de línea. */
internal fun unescape(text: String): String = ENTITY.replace(text.replace("\r\n", "\n").replace('\r', '\n')) {
    when (val name = it.groupValues[1]) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> String(Character.toChars(if (name[1] == 'x') name.drop(2).toInt(16) else name.drop(1).toInt()))
    }
}

private val ENTITY = Regex("&(amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")
