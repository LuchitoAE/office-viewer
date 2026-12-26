package dev.aquino.officeviewer

import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject

/** Punto del PDF que quedó en el centro de la pantalla: página (desde 0) y coordenadas en ella. */
data class ReadingPosition(val page: Int, val x: Float, val y: Float)

data class Recent(val uri: String, val name: String, val position: ReadingPosition? = null)

private const val MAX_RECENTS = 30

/** Pone el documento el primero conservando su posición de lectura. */
fun List<Recent>.withOpened(uri: String, name: String): List<Recent> {
    val position = find { it.uri == uri }?.position
    return (listOf(Recent(uri, name, position)) + filter { it.uri != uri }).take(MAX_RECENTS)
}

fun List<Recent>.withPosition(uri: String, position: ReadingPosition): List<Recent> =
    map { if (it.uri == uri) it.copy(position = position) else it }

fun List<Recent>.toJson(): String = JSONArray(
    map { recent ->
        JSONObject().put("uri", recent.uri).put("name", recent.name).apply {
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
