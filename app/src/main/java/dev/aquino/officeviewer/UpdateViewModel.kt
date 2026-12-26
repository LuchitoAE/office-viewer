package dev.aquino.officeviewer

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LATEST_RELEASE =
    "https://api.github.com/repos/LuchitoAE/office-viewer/releases/latest"
private const val INSTALL_STATUS = "dev.aquino.officeviewer.INSTALL_STATUS"

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val progress: Float) : UpdateState
    /** Android muestra su propia pantalla de confirmación. */
    data object Installing : UpdateState
    data object Failed : UpdateState
}

class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("updates", Context.MODE_PRIVATE)

    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                        ?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                PackageInstaller.STATUS_SUCCESS -> state = UpdateState.Idle
                PackageInstaller.STATUS_FAILURE_ABORTED -> state = UpdateState.Idle
                else -> {
                    Log.w("Update", "Instalación: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    state = UpdateState.Failed
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            application,
            installReceiver,
            IntentFilter(INSTALL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val elapsed = System.currentTimeMillis() - prefs.getLong("lastCheck", 0)
        if (!BuildConfig.DEBUG && elapsed !in 0..1.days.inWholeMilliseconds) check(silent = true)
    }

    /** En silencio, solo avisa si hay versión nueva. */
    fun check(silent: Boolean = false) {
        if (!silent) state = UpdateState.Checking
        launchOrFail(silent) {
            val release = withContext(Dispatchers.IO) { fetchLatest() }
            prefs.edit { putLong("lastCheck", System.currentTimeMillis()) }
            state = when {
                release != null && isNewer(release.version, BuildConfig.VERSION_NAME) ->
                    UpdateState.Available(release)
                silent -> UpdateState.Idle
                else -> UpdateState.UpToDate
            }
        }
    }

    fun install(release: Release) {
        state = UpdateState.Downloading(0f)
        launchOrFail {
            val apk = download(release)
            state = UpdateState.Installing
            withContext(Dispatchers.IO) { startInstall(apk) }
        }
    }

    fun dismiss() {
        state = UpdateState.Idle
    }

    override fun onCleared() = getApplication<Application>().unregisterReceiver(installReceiver)

    private fun launchOrFail(silent: Boolean = false, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Update", "Falló la actualización", e)
                state = if (silent) UpdateState.Idle else UpdateState.Failed
            }
        }
    }

    private fun fetchLatest(): Release? = connect(LATEST_RELEASE) { connection ->
        // 404: todavía no hay ningún release publicado.
        if (connection.responseCode == HttpURLConnection.HTTP_NOT_FOUND) return@connect null
        connection.requireOk()
        releaseFromJson(connection.inputStream.bufferedReader().readText())
    }

    private suspend fun download(release: Release): File = withContext(Dispatchers.IO) {
        val file = File(getApplication<Application>().cacheDir, "update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        connect(release.apkUrl) { connection ->
            connection.requireOk()
            val total = connection.contentLengthLong
            var done = 0L
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        done += count
                        if (total > 0) state = UpdateState.Downloading(done.toFloat() / total)
                    }
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != release.sha256) {
            file.delete()
            throw IOException("La huella SHA-256 no coincide")
        }
        file
    }

    private fun startInstall(apk: File) {
        val context = getApplication<Application>()
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("update", 0, apk.length()).use { output ->
                apk.inputStream().use { it.copyTo(output) }
                session.fsync(output)
            }
            // Mutable: el sistema añade el resultado al intent.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val status = PendingIntent.getBroadcast(
                context,
                id,
                Intent(INSTALL_STATUS).setPackage(context.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            )
            session.commit(status.intentSender)
        }
        apk.delete()
    }

    private inline fun <T> connect(url: String, block: (HttpURLConnection) -> T): T {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        return try {
            block(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun HttpURLConnection.requireOk() {
        if (responseCode != HttpURLConnection.HTTP_OK) throw IOException("HTTP $responseCode")
    }
}
