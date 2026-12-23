package com.makoba.urano

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Sistema de actualización: mira la última "Release" del repositorio de GitHub,
 * compara su número con el de la app instalada y, si es más nueva, descarga el APK
 * y abre el instalador de Android.
 * Desde la página del simulador se usa como window.GestSim.
 */
class Updater(private val act: AppCompatActivity, private val web: WebView) {

    companion object {
        const val REPO = "makobita/GESTSIM"
        const val API = "https://api.github.com/repos/$REPO/releases/latest"
        const val PAGE = "https://github.com/$REPO/releases/latest"
    }

    private val main = Handler(Looper.getMainLooper())
    private var apkUrl: String? = null
    private var pendingApk: File? = null
    @Volatile private var busy = false

    private fun send(state: String, extra: Map<String, Any?> = emptyMap()) {
        val o = JSONObject().put("state", state)
        for ((k, v) in extra) o.put(k, v)
        main.post { web.evaluateJavascript("window.gsUpdate&&window.gsUpdate($o)", null) }
    }

    @JavascriptInterface fun getVersion(): String = BuildConfig.VERSION_NAME
    @JavascriptInterface fun getVersionCode(): Int = BuildConfig.VERSION_CODE

    /** número final de una etiqueta: v1.0.4 -> 4 */
    private fun buildOf(tag: String) = Regex("(\\d+)\\s*$").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun connect(u: String) = (URL(u).openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        useCaches = false
        setRequestProperty("User-Agent", "GESTSIM-Android")
        setRequestProperty("Cache-Control", "no-cache")
        connectTimeout = 15000; readTimeout = 15000
    }

    /**
     * Última versión publicada. Primero por la página normal de GitHub (releases/latest redirige a
     * .../releases/tag/v1.0.N y no tiene límite de consultas); si falla, por la API (60 por hora y conexión).
     */
    private fun latestTag(): String {
        var why = ""
        try {
            val c = connect(PAGE)
            val code = c.responseCode
            val tag = c.getHeaderField("Location")?.substringAfter("/releases/tag/", "")?.substringBefore('?') ?: ""
            c.disconnect()
            if (buildOf(tag) > 0) return tag
            why = "web $code"
        } catch (e: Exception) { why = "web: ${e.message}" }
        val c = connect(API).apply { setRequestProperty("Accept", "application/vnd.github+json") }
        if (c.responseCode !in 200..299) throw Exception("GitHub no responde ($why, api ${c.responseCode})")
        val tag = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("tag_name")
        if (buildOf(tag) == 0) throw Exception("versión no reconocida: $tag")
        return tag
    }

    @JavascriptInterface
    fun checkUpdate() {
        if (busy) return
        busy = true
        thread {
            try {
                val tag = latestTag()
                if (buildOf(tag) > BuildConfig.VERSION_CODE) {
                    apkUrl = "https://github.com/$REPO/releases/download/$tag/GESTSIM.apk"
                    send("available", mapOf("version" to tag))
                } else {
                    send("none", mapOf("version" to "v" + BuildConfig.VERSION_NAME, "latest" to tag))
                }
            } catch (e: Exception) {
                send("error", mapOf("msg" to (e.message ?: "sin conexión")))
            } finally { busy = false }
        }
    }

    @JavascriptInterface
    fun downloadUpdate() {
        val url = apkUrl ?: run { send("error", mapOf("msg" to "Busca la actualización primero.")); return }
        if (busy) return
        busy = true
        thread {
            try {
                val dir = File(act.cacheDir, "updates").apply { mkdirs() }
                val out = File(dir, "GESTSIM.apk")
                fun open(u: String) = (URL(u).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    setRequestProperty("User-Agent", "GESTSIM-Android")
                    connectTimeout = 20000; readTimeout = 30000
                }
                // GitHub redirige a su servidor de archivos
                var c = open(url)
                var hops = 0
                while (c.responseCode in 300..399 && hops++ < 6) {
                    val loc = c.getHeaderField("Location") ?: break
                    c.disconnect(); c = open(loc)
                }
                if (c.responseCode !in 200..299) throw Exception("descarga ${c.responseCode}")
                val total = c.contentLengthLong
                var done = 0L; var lastPct = -1
                c.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            o.write(buf, 0, n); done += n
                            if (total > 0) {
                                val pct = (done * 100 / total).toInt()
                                if (pct != lastPct) { lastPct = pct; send("progress", mapOf("pct" to pct)) }
                            }
                        }
                    }
                }
                main.post { install(out) }
            } catch (e: Exception) {
                send("error", mapOf("msg" to (e.message ?: "fallo en la descarga")))
            } finally { busy = false }
        }
    }

    private fun install(f: File) {
        if (!act.packageManager.canRequestPackageInstalls()) {
            pendingApk = f
            send("permission")
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            return
        }
        send("install")
        val uri = FileProvider.getUriForFile(act, act.packageName + ".fileprovider", f)
        act.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }

    /** al volver de dar el permiso, instala lo que quedó pendiente */
    fun onResume() {
        val f = pendingApk ?: return
        if (act.packageManager.canRequestPackageInstalls()) { pendingApk = null; install(f) }
    }

    @JavascriptInterface
    fun openReleases() {
        main.post { act.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGE))) }
    }
}
