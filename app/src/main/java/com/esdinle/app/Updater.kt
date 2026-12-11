package com.esdinle.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Uygulama içinden güncelleme: GitHub'daki son sürümü bulur, indirir, üstüne kurar. */
object Updater {
    private const val API = "https://api.github.com/repos/trolumtt-star/E-dinle/releases/latest"

    @Volatile var status = ""
    @Volatile var latestCode = 0
    @Volatile var latestName = ""
    @Volatile var apkUrl: String? = null
    @Volatile var busy = false

    fun currentCode(ctx: Context): Int = try {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    } catch (e: Exception) { 0 }

    fun currentName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    val hasUpdate get() = apkUrl != null

    fun check(ctx: Context, quiet: Boolean = false) {
        if (busy) return
        busy = true
        if (!quiet) status = "Denetleniyor…"
        val app = ctx.applicationContext
        Thread {
            try {
                val c = URL(API).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", "EsDinle")
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 8000; c.readTimeout = 8000
                val txt = c.inputStream.bufferedReader().use { it.readText() }
                val j = JSONObject(txt)
                val tag = j.optString("tag_name")
                val code = tag.substringAfterLast('.').toIntOrNull() ?: 0
                val assets = j.optJSONArray("assets")
                var url: String? = null
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url")
                }
                latestCode = code
                latestName = tag
                if (code > currentCode(app) && url != null) {
                    apkUrl = url
                    status = "Yeni sürüm var: $tag"
                } else {
                    apkUrl = null
                    if (!quiet) status = "En güncel sürümdesin."
                }
            } catch (e: Exception) {
                if (!quiet) status = "Denetlenemedi (internet var mı?)"
            } finally { busy = false }
        }.start()
    }

    fun install(act: Activity) {
        val url = apkUrl ?: return
        if (busy) return
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            status = "Bir kereliğine ‘Bu kaynaktan yüklemeye izin ver’i aç, sonra tekrar Güncelle'ye bas."
            try {
                act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            } catch (_: Exception) {}
            return
        }
        busy = true
        status = "İndiriliyor…"
        val app = act.applicationContext
        Thread {
            try {
                var c = URL(url).openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", "EsDinle")
                c.instanceFollowRedirects = true
                c.connectTimeout = 15000; c.readTimeout = 30000
                // GitHub başka bir adrese yönlendirir
                var hops = 0
                while (c.responseCode in 300..399 && hops++ < 5) {
                    val loc = c.getHeaderField("Location") ?: break
                    c.disconnect()
                    c = URL(loc).openConnection() as HttpURLConnection
                    c.setRequestProperty("User-Agent", "EsDinle")
                }
                val total = c.contentLengthLong
                val pi = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = pi.createSession(params)
                pi.openSession(id).use { s ->
                    s.openWrite("EsDinle.apk", 0, if (total > 0) total else -1).use { out ->
                        c.inputStream.use { inp ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val r = inp.read(buf)
                                if (r < 0) break
                                out.write(buf, 0, r)
                                done += r
                                if (total > 0) status = "İndiriliyor… %${done * 100 / total}"
                            }
                        }
                        s.fsync(out)
                    }
                    status = "Kuruluyor…"
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pin = PendingIntent.getBroadcast(app, 7, Intent(app, InstallReceiver::class.java), flags)
                    s.commit(pin.intentSender)
                }
            } catch (e: Exception) {
                status = "Güncelleme olmadı: ${e.message}"
            } finally { busy = false }
        }.start()
    }
}

/** Kurulum onayı gerekirse Android'in "Güncelle" ekranını açar. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { ctx.startActivity(confirm) } catch (_: Exception) {}
                }
                Updater.status = "Açılan ekranda ‘Güncelle’ye bas."
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.status = "Güncellendi ✓"
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                Updater.status = if (msg.contains("signature", true) || msg.contains("conflict", true) ||
                    msg.contains("INCOMPATIBLE", true))
                    "Bu sürüm farklı anahtarla imzalanmış. Bir kereliğine eski uygulamayı silip yenisini kur, sonra güncellemeler tek tıkla olur."
                else "Kurulamadı: $msg"
            }
        }
    }
}
