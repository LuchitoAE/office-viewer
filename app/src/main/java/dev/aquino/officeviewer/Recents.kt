package dev.aquino.officeviewer

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dónde se quedó la lectura. En PDF, el punto que estaba en el centro de la pantalla: página (desde
 * 0) y coordenadas en ella. En Word, el primer elemento visible y, en [y], los píxeles ya pasados.
 * En PowerPoint, la primera diapositiva visible y, en [y], la parte ya pasada, de 0 a 1.
 * En Excel, la hoja y el desplazamiento en píxeles de Excel.
 */
data class ReadingPosition(val page: Int, val x: Float, val y: Float)

/** Los formatos antiguos ([oldMime], [oldExtension]) se convierten al abrirlos; las copias se guardan en el nuevo. */
enum class DocumentType(val mime: String, val extension: String, val oldMime: String? = null, val oldExtension: String? = null) {
    PDF("application/pdf", ".pdf"),
    WORD("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx", "application/msword", ".doc"),
    EXCEL("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx", "application/vnd.ms-excel", ".xls"),
    POWERPOINT("application/vnd.openxmlformats-officedocument.presentationml.presentation", ".pptx"),
}

data class Recent(
    val uri: String,
    val name: String,
    val position: ReadingPosition? = null,
    val type: DocumentType = DocumentType.PDF,
)

private const val MAX_RECENTS = 30

/** Pone el documento el primero conservando su posición de lectura. */
fun List<Recent>.withOpened(uri: String, name: String, type: DocumentType): List<Recent> {
    val position = find { it.uri == uri }?.position
    return (listOf(Recent(uri, name, position, type)) + filter { it.uri != uri }).take(MAX_RECENTS)
}

fun List<Recent>.withPosition(uri: String, position: ReadingPosition): List<Recent> =
    map { if (it.uri == uri) it.copy(position = position) else it }

fun List<Recent>.toJson(): String = JSONArray(
    map { recent ->
        JSONObject().put("uri", recent.uri).put("name", recent.name).put("type", recent.type.name).apply {
            recent.position?.let {
                put("page", it.page).put("x", it.x.toDouble()).put("y", it.y.toDouble())
            }
        }
    },
).toString()

fun recentsFromJson(json: String): List<Recent> {
    val array = JSONArray(json)
    return List(array.length()) { i ->
        val item = array.getJSONObject(i)
        Recent(
            uri = item.getString("uri"),
            name = item.getString("name"),
            position = if (item.has("page")) {
                ReadingPosition(
                    item.getInt("page"),
                    item.getDouble("x").toFloat(),
                    item.getDouble("y").toFloat(),
                )
            } else null,
            // La v0.1.0 solo abría PDF y no guardaba el tipo.
            type = DocumentType.valueOf(item.optString("type", DocumentType.PDF.name)),
        )
    }
}

/** Guarda los recientes y mantiene solo los permisos de lectura de los que siguen en la lista. */
class RecentsStore(context: Context) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("recents", Context.MODE_PRIVATE)

    fun load(): List<Recent> = prefs.getString("items", null)?.let(::recentsFromJson).orEmpty()

    fun save(recents: List<Recent>) = prefs.edit { putString("items", recents.toJson()) }

    /** Devuelve false si la app de origen no permite volver a abrir el archivo más adelante. */
    fun keepAccess(uri: String): Boolean = try {
        resolver.takePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        false
    }

    fun releaseAccess(uri: String) = try {
        resolver.releasePersistableUriPermission(uri.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: SecurityException) {
        // El permiso ya no existía.
    }
}
