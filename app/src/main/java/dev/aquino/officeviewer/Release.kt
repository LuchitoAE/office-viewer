package dev.aquino.officeviewer

import org.json.JSONObject

/** Una versión publicada en GitHub Releases. */
data class Release(val version: String, val notes: String, val apkUrl: String, val sha256: String)

/** Devuelve null si el release no trae un APK con su huella SHA-256. */
fun releaseFromJson(json: String): Release? {
    val release = JSONObject(json)
    val assets = release.getJSONArray("assets")
    val apk = (0 until assets.length()).map(assets::getJSONObject)
        .find { it.getString("name").endsWith(".apk") } ?: return null
    val digest = apk.optString("digest")
    if (!digest.startsWith("sha256:")) return null
    return Release(
        version = release.getString("tag_name").removePrefix("v"),
        notes = release.optString("body").trim(),
        apkUrl = apk.getString("browser_download_url"),
        sha256 = digest.removePrefix("sha256:"),
    )
}

fun isNewer(candidate: String, installed: String): Boolean {
    val new = candidate.split(".").map { it.toIntOrNull() ?: return false }
    val old = installed.split(".").map { it.toIntOrNull() ?: return false }
    for (i in 0 until maxOf(new.size, old.size)) {
        val difference = new.getOrElse(i) { 0 } - old.getOrElse(i) { 0 }
        if (difference != 0) return difference > 0
    }
    return false
}
