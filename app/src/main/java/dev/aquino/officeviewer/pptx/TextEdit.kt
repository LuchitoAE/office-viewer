package dev.aquino.officeviewer.pptx

import dev.aquino.officeviewer.docx.kid
import dev.aquino.officeviewer.docx.kids
import java.util.IdentityHashMap
import org.w3c.dom.Element

/** Lo que se cambia del formato de un texto; lo que es null se queda como estaba. */
data class TextChange(
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val size: Float? = null,
    /** RGB, sin alfa. */
    val color: Int? = null,
)

/** Algo que se copia entero si no se toca: un salto de línea o un campo como el número de página. */
private class Atom(val element: Element, val length: Int)

/** Una letra y el tramo (`a:r`) del que toma su formato. */
private class Letter(val char: Char, val run: Element?, val atom: Atom? = null)

private class TypedLine(val properties: Element?, val end: Element?, val letters: List<Letter>)

private val PLAIN = setOf("pPr", "r", "br", "fld", "endParaRPr")
private val FILLS = setOf("noFill", "solidFill", "gradFill", "blipFill", "pattFill", "grpFill")
private val BAD_XML = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]")

/**
 * El texto de una caja ([body] es su `txBody`), para cambiarlo sin perder el formato de cada tramo. Los
 * párrafos y los saltos de línea se ven igual, como `\n`; lo que se escribe con Intro es un párrafo.
 */
class BoxText(private val body: Element) {
    private val space = body.kids("p").firstOrNull()?.namespaceURI ?: body.kid("bodyPr")?.namespaceURI
    private val prefix = (body.kids("p").firstOrNull() ?: body.kid("bodyPr"))?.prefix.let { if (it == null) "" else "$it:" }
    private var lines: List<TypedLine> = body.kids("p").map(::read)

    val text: String get() = lines.joinToString("\n") { line -> String(CharArray(line.letters.size) { line.letters[it].char }) }

    private fun read(p: Element) = TypedLine(
        p.kid("pPr"), p.kid("endParaRPr"),
        p.kids().flatMap { part ->
            when (part.localName) {
                "r" -> part.kid("t")?.textContent.orEmpty().map { Letter(it, part) }
                "br" -> listOf(Letter('\n', null, Atom(part, 1)))
                "fld" -> part.kid("t")?.textContent.orEmpty().let { text -> Atom(part, text.length).let { atom -> text.map { Letter(it, null, atom) } } }
                else -> emptyList()
            }
        },
    )

    /** Cambia solo lo que difiere entre [text] y [new]. */
    fun replace(new: String) {
        val old = text
        var start = 0
        while (start < minOf(old.length, new.length) && old[start] == new[start]) start++
        var same = 0
        while (same < minOf(old.length, new.length) - start && old[old.length - 1 - same] == new[new.length - 1 - same]) same++
        if (start == old.length && start == new.length) return
        replace(start, old.length - same, new.substring(start, new.length - same).replace(BAD_XML, ""))
        write()
    }

    private fun replace(from: Int, to: Int, inserted: String) {
        val (first, a) = locate(from)
        val (last, b) = locate(to)
        val head = lines[first].letters.subList(0, a)
        val tail = lines[last].letters.subList(b, lines[last].letters.size)
        val like = (head.lastOrNull() ?: lines[first].letters.getOrNull(a) ?: tail.firstOrNull())?.let { it.run ?: it.atom?.let { atom -> run(atom.element.kid("rPr")) } }
            ?: run(lines[first].end)
        val typed = inserted.split('\n').map { line -> line.map { Letter(it, like) } }
        // Al borrar párrafos enteros, el que queda conserva su aspecto y no el de los borrados.
        val top = if (head.isEmpty() && inserted.isEmpty()) lines[last] else lines[first]
        val new = typed.mapIndexed { i, line ->
            TypedLine(
                top.properties,
                if (i == typed.lastIndex) lines[last].end ?: lines[first].end else lines[first].end,
                (if (i == 0) head else emptyList()) + line + if (i == typed.lastIndex) tail else emptyList(),
            )
        }.map { if (it.letters.isEmpty() && it.end == null) TypedLine(it.properties, mark(like), it.letters) else it }
        lines = lines.subList(0, first) + new + lines.subList(last + 1, lines.size)
    }

    private fun locate(position: Int): Pair<Int, Int> {
        var rest = position
        lines.forEachIndexed { i, line ->
            if (rest <= line.letters.size) return i to rest
            rest -= line.letters.size + 1
        }
        return lines.lastIndex to lines.last().letters.size
    }

    /** Da formato a las letras de [from] a [to]. */
    fun format(from: Int, to: Int, change: TextChange) {
        val changed = IdentityHashMap<Element, Element>()
        var at = 0
        lines = lines.map { line ->
            val start = at
            at += line.letters.size + 1
            if (start > to || at - 1 < from) return@map line
            val letters = line.letters.mapIndexed { i, letter ->
                if (start + i !in from until to) return@mapIndexed letter
                val source = letter.run ?: letter.atom!!.element
                val new = changed.getOrPut(source) { (source.cloneNode(true) as Element).also { properties(it).apply(change) } }
                if (letter.run != null) Letter(letter.char, new) else Letter(letter.char, null, Atom(new, letter.atom!!.length).let { atoms.getOrPut(new) { it } })
            }
            // Lo que se escriba después del final, o en una línea vacía, sigue igual.
            val end = if (start + line.letters.size in from..to && (from < to || letters.isEmpty())) {
                (line.end?.cloneNode(true) as Element? ?: mark(letters.lastOrNull()?.run)).also { it.apply(change) }
            } else line.end
            TypedLine(line.properties, end, letters)
        }
        write()
    }

    private val atoms = IdentityHashMap<Element, Atom>()

    private fun Element.apply(change: TextChange) {
        fun flag(name: String, on: Boolean?) { if (on != null) setAttribute(name, if (on) "1" else "0") }
        flag("b", change.bold)
        flag("i", change.italic)
        change.underline?.let { setAttribute("u", if (it) "sng" else "none") }
        change.size?.let { setAttribute("sz", (it * 100).toInt().toString()) }
        change.color?.let { color ->
            kids().filter { it.localName in FILLS }.forEach(::removeChild)
            val fill = make("solidFill")
            fill.appendChild(make("srgbClr").apply { setAttribute("val", "%06X".format(java.util.Locale.ROOT, color and 0xFFFFFF)) })
            // El relleno va detrás del contorno y delante de todo lo demás.
            insertBefore(fill, kids().firstOrNull { it.localName != "ln" })
        }
    }

    private fun make(name: String) = body.ownerDocument.createElementNS(space, prefix + name)

    private fun properties(run: Element): Element = run.kid("rPr") ?: make("rPr").also { run.insertBefore(it, run.firstChild) }

    private fun renamed(source: Element?, name: String): Element {
        val new = make(name)
        if (source != null) {
            for (i in 0 until source.attributes.length) source.attributes.item(i).let { new.setAttributeNS(it.namespaceURI, it.nodeName, it.nodeValue) }
            source.kids().forEach { new.appendChild(it.cloneNode(true)) }
        }
        return new
    }

    /** Un tramo nuevo con el formato [like]. */
    private fun run(like: Element?): Element = make("r").apply {
        if (like != null) appendChild(renamed(like, "rPr"))
        appendChild(make("t"))
    }

    /** El formato de una línea sin texto, tomado de [run]; un enlace no tiene sentido ahí. */
    private fun mark(run: Element?): Element = renamed(run?.kid("rPr"), "endParaRPr").apply {
        kids().filter { it.localName == "hlinkClick" || it.localName == "hlinkMouseOver" }.forEach(::removeChild)
    }

    private fun write() {
        val after = body.kids("p").lastOrNull()?.nextSibling
        val new = lines.map(::element)
        body.kids("p").forEach(body::removeChild)
        new.forEach { body.insertBefore(it, after) }
        lines = new.map(::read)
        atoms.clear()
    }

    private fun element(line: TypedLine): Element = make("p").apply {
        line.properties?.let { appendChild(it.cloneNode(true)) }
        var i = 0
        while (i < line.letters.size) {
            val first = line.letters[i]
            val atom = first.atom
            val stop = i + if (atom == null) line.letters.drop(i).takeWhile { it.run === first.run }.size
            else line.letters.drop(i).takeWhile { it.atom === atom }.size
            if (atom != null && stop - i == atom.length) {
                appendChild(atom.element.cloneNode(true))
            } else {
                // Un campo a medio borrar pasa a ser texto normal.
                val piece = first.run?.cloneNode(true) as Element? ?: run(atom?.element?.kid("rPr"))
                val content = piece.kid("t") ?: make("t").also(piece::appendChild)
                content.textContent = line.letters.subList(i, stop).joinToString("") { it.char.toString() }
                appendChild(piece)
            }
            i = stop
        }
        line.end?.let { appendChild(it.cloneNode(true)) }
    }

    companion object {
        /** Las fórmulas se perderían al reescribir el párrafo. */
        fun canEdit(body: Element) = body.kids("p").let { lines -> lines.isNotEmpty() && lines.all { p -> p.kids().all { it.localName in PLAIN } } }
    }
}
