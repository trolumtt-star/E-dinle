package com.esdinle.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Ortak ayarlar ve küçük yardımcılar. */
object P {
    const val AUDIO_PORT = 47800
    const val BEACON_PORT = 47801
    const val SR = 48000
    const val FRAMES = 240                 // 5 ms'lik paket
    const val PAYLOAD = FRAMES * 4         // 16 bit stereo
    const val HDR = 9                      // A + seq(4) + ses(1) + bayrak(1) + yayıncı gecikmesi(2)
    const val PKT_MS = 5
    const val BEACON = "ESDINLE1|"

    fun ipv4List(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (e: Exception) { emptyList() }

    fun broadcasts(): List<InetAddress> {
        val l = mutableListOf<InetAddress>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { l.add(it) }
            }
        } catch (_: Exception) {}
        try { l.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        return l
    }

    fun notif(ctx: Context, text: String): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("esdinle", "Eş Dinle", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(ctx, "esdinle")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Eş Dinle")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    /** Wi-Fi'nin güç tasarrufuna girip gecikme yapmasını engeller. */
    fun wifiLock(ctx: Context): WifiManager.WifiLock? = try {
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wm.createWifiLock(mode, "esdinle").apply { setReferenceCounted(false); acquire() }
    } catch (e: Exception) { null }

    fun wakeLock(ctx: Context): PowerManager.WakeLock? = try {
        ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "esdinle:ses")
            .apply { setReferenceCounted(false); acquire() }
    } catch (e: Exception) { null }
}
