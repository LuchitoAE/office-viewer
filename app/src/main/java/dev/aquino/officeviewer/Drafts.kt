package dev.aquino.officeviewer

import dev.aquino.officeviewer.xlsx.CellPos
import java.io.File
import org.json.JSONException
import org.json.JSONObject

/** Lo que había a medio escribir en una celda de Excel. */
data class HalfTyped(val at: CellPos, val text: String)

/** Cambios sin guardar de un documento que se quedó abierto. [file] es la copia que se habría guardado. */
data class Draft(val uri: String, val name: String, val type: DocumentType, val file: File, val typed: HalfTyped? = null)

/**
 * Copia de seguridad de los cambios sin guardar, por si Android cierra la app. Solo hay una, porque
 * solo hay un documento abierto. El índice se escribe lo último: si algo se corta, vale la anterior.
 */
class DraftStore(private val dir: File) {
    private val index = File(dir, "index.json")

    fun load(): Draft? = try {
        val json = JSONObject(index.readText())
        val typed = json.optJSONObject("typed")?.let {
            HalfTyped(CellPos(it.getInt("sheet"), it.getInt("row"), it.getInt("column")), it.getString("text"))
        }
        Draft(
            json.getString("uri"), json.getString("name"), DocumentType.valueOf(json.getString("type")),
            File(dir, json.getString("file")), typed,
        ).takeIf { it.file.isFile }
    } catch (_: java.io.IOException) {
        null
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    fun save(uri: String, name: String, type: DocumentType, typed: HalfTyped?, write: (File) -> Unit) {
        dir.mkdirs()
        val file = File.createTempFile("draft", null, dir)
        try {
            write(file)
            val json = JSONObject().put("uri", uri).put("name", name).put("type", type.name).put("file", file.name)
            typed?.let {
                json.put("typed", JSONObject().put("sheet", it.at.sheet).put("row", it.at.row).put("column", it.at.column).put("text", it.text))
            }
            val new = File(dir, "index.new")
            new.writeText(json.toString())
            if (!new.renameTo(index)) throw java.io.IOException("No se pudo guardar el borrador")
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
        dir.listFiles()?.forEach { if (it != file && it != index) it.delete() }
    }

    fun delete() {
        index.delete()
        dir.listFiles()?.forEach { it.delete() }
    }
}
