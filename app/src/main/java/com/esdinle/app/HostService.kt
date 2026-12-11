package com.esdinle.app

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Yayıncı: telefonda çalan sesi (TikTok, YouTube, Spotify...) yakalar ve yerel ağdaki
 * dinleyicilere 5 ms'lik sıkıştırılmamış paketlerle yollar.
 *
 * Eşit mod: bu telefonun normal medya sesi kısılır; yakalanan ses bu telefonun kulaklığına
 * da uygulama üzerinden, istenen kadar geciktirilerek çalınır. Böylece iki kulaklık tam aynı
 * anda duyar (video biraz önde kalır).
 */
@RequiresApi(Build.VERSION_CODES.Q)
class HostService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile var running = false
        @Volatile var clientCount = 0
        @Volatile var testMode = false
        @Volatile var calibUntil = 0L
        @Volatile var level = 0f
        @Volatile var error: String? = null
        /** Kullanıcının istediği: eşit mod açık mı */
        @Volatile var equalMode = false
        /** Eşit modda bu telefonun sesi (0..1) */
        @Volatile var equalVolume = -1f
        /** Eşit modda bu telefonun kendi sesini ne kadar geciktirdiği (ms) */
        @Volatile var hostDelayMs = 0
        @Volatile var hostDelayVersion = 0
        @Volatile var localBufMs = 0
        /** Eşit modun durumu / hata mesajı (ekranda gösterilir) */
        @Volatile var equalInfo = ""
        val clicking get() = testMode || SystemClock.elapsedRealtime() < calibUntil
    }

    @Volatile private var alive = false
    @Volatile private var applied = false
    private var projection: MediaProjection? = null
    private var sock: DatagramSocket? = null
    private val clients = ConcurrentHashMap<InetSocketAddress, Long>()
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var local = Player(AudioAttributes.USAGE_VOICE_COMMUNICATION)
    private var localStream = AudioManager.STREAM_VOICE_CALL
    private lateinit var am: AudioManager
    private var savedMusic = 0
    private var savedVoice = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (alive) return START_NOT_STICKY
        ServiceCompat.startForeground(
            this, 1, P.notif(this, "Ses paylaşılıyor"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        am = getSystemService(AudioManager::class.java)
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = try { if (data != null) mpm.getMediaProjection(code, data) else null } catch (e: Exception) { null }
        if (mp == null) {
            error = "Ses paylaşım izni alınamadı"
            stopSelf(); return START_NOT_STICKY
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        try {
            sock = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(P.AUDIO_PORT))
            }
        } catch (e: Exception) {
            error = "Ağ portu açılamadı: ${e.message}"
            stopSelf(); return START_NOT_STICKY
        }

        error = null; alive = true; running = true
        wifiLock = P.wifiLock(this)
        wakeLock = P.wakeLock(this)
        spawn { recvLoop() }
        spawn { beaconLoop() }
        spawn { captureLoop() }
        spawn { clickLoop() }
        spawn { equalLoop() }
        return START_NOT_STICKY
    }

    private fun spawn(f: () -> Unit) {
        val t = Thread {
            try { f() } catch (e: Exception) { if (alive) error = e.message }
        }
        t.priority = Thread.MAX_PRIORITY
        t.start()
    }

    private fun recvLoop() {
        val s = sock ?: return
        val b = ByteArray(64)
        val p = DatagramPacket(b, b.size)
        while (alive) {
            p.length = b.size
            s.receive(p)
            if (p.length < 1) continue
            val addr = InetSocketAddress(p.address, p.port)
            val now = SystemClock.elapsedRealtime()
            when (b[0]) {
                'H'.code.toByte() -> clients[addr] = now
                'C'.code.toByte() -> calibUntil = now + 11500
                'D'.code.toByte() -> if (p.length >= 3) {
                    hostDelayMs = (((b[1].toInt() and 0xff) shl 8) or (b[2].toInt() and 0xff)).coerceIn(0, 800)
                    val l = local
                    l.lockedMs = l.jitterMs
                    hostDelayVersion++
                }
                'P'.code.toByte() -> {
                    clients[addr] = now
                    b[0] = 'Q'.code.toByte()
                    try { s.send(DatagramPacket(b, p.length, p.address, p.port)) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun beaconLoop() {
        DatagramSocket().use { s ->
            s.broadcast = true
            val msg = (P.BEACON + Build.MODEL).toByteArray()
            while (alive) {
                for (a in P.broadcasts()) {
                    try { s.send(DatagramPacket(msg, msg.size, a, P.BEACON_PORT)) } catch (_: Exception) {}
                }
                val now = SystemClock.elapsedRealtime()
                clients.entries.removeIf { now - it.value > 4000 }
                clientCount = clients.size
                try { Thread.sleep(1000) } catch (_: InterruptedException) {}
            }
        }
    }

    /** Bu telefona bağlı kulaklık (Bluetooth ya da kablolu). */
    private fun headphone(): AudioDeviceInfo? {
        val want = mutableListOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID
        )
        if (Build.VERSION.SDK_INT >= 31) want.add(0, AudioDeviceInfo.TYPE_BLE_HEADSET)
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        for (t in want) outs.firstOrNull { it.type == t }?.let { return it }
        return null
    }

    private fun maxLevel(ms: Long): Float {
        var m = 0f
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end && alive) {
            if (level > m) m = level
            try { Thread.sleep(20) } catch (_: InterruptedException) {}
        }
        return m
    }

    private fun fail(msg: String) {
        equalInfo = msg
        equalMode = false
    }

    /**
     * Eşit modu açar. Sırayla:
     * 1) Bu telefonun kulaklığına, medya sesinden bağımsız giden bir ses yolu arar ve
     *    sesin gerçekten kulaklığa gittiğini Android'e sorarak doğrular.
     * 2) Medya sesini kısar ve yakalamanın hâlâ ses aldığını kontrol eder.
     * Biri olmazsa sesi eski haline getirir ve nedenini yazar.
     */
    private fun turnOn(): Boolean {
        val dev = headphone() ?: run {
            fail("Eşit mod için bu telefona kulaklık bağlı olmalı."); return false
        }
        val maxM = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        savedMusic = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (equalVolume < 0) equalVolume = maxOf(savedMusic, maxM / 2).toFloat() / maxM

        equalInfo = "Kulaklık yolu aranıyor…"
        val tries = listOf(
            Triple(AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioManager.STREAM_VOICE_CALL, "görüşme kanalı"),
            Triple(AudioAttributes.USAGE_ALARM, AudioManager.STREAM_ALARM, "alarm kanalı")
        )
        var found: Player? = null
        var name = ""
        for ((usage, stream, label) in tries) {
            val saved = am.getStreamVolume(stream)
            val maxS = maxOf(1, am.getStreamMaxVolume(stream))
            setVol(stream, maxOf(1, (equalVolume * maxS).roundToInt()))
            val p = Player(usage, dev)
            p.start()
            var ok = false
            val end = SystemClock.elapsedRealtime() + 1500
            while (SystemClock.elapsedRealtime() < end) {
                if (p.routedType == dev.type) { ok = true; break }
                try { Thread.sleep(50) } catch (_: InterruptedException) {}
            }
            if (ok) { found = p; localStream = stream; savedVoice = saved; name = label; break }
            p.stop()
            setVol(stream, saved)
        }
        if (found == null) {
            fail("Bu telefon kulaklığa ikinci bir ses yolu açmıyor, eşit mod bu telefonda çalışmaz. Diğer telefonu yayıncı yapıp orada deneyin.")
            return false
        }

        // Medya sesini kıs, yakalama hâlâ ses alıyor mu bak
        val before = maxLevel(800)
        setVol(AudioManager.STREAM_MUSIC, 0)
        local = found
        local.lockedMs = 0
        applied = true
        if (before > 0.02f) {
            val after = maxLevel(1200)
            if (after < 0.003f) {
                restore()
                fail("Bu telefonda ses kısılınca paylaşılan ses de kesiliyor, eşit mod burada çalışmaz. Diğer telefonu yayıncı yapıp orada deneyin.")
                return false
            }
            equalInfo = "Eşit mod açık ($name). Bu telefonun kulaklığı sessizse aşağıdaki ‘Mutlak ses’ ayarını yap."
        } else {
            equalInfo = "Eşit mod açık ($name). Bir video oynat: bu telefonun kulaklığı sessizse aşağıdaki ‘Mutlak ses’ ayarını yap."
        }
        return true
    }

    private fun equalLoop() {
        val maxM = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        while (alive) {
            if (equalMode && !applied) {
                if (!turnOn()) { try { Thread.sleep(300) } catch (_: InterruptedException) {}; continue }
            }
            if (applied && equalMode) {
                // Tuşla ses açıldıysa onu eşit mod sesine ekle, medya sesini yine 0 yap
                val m = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (m > 0) {
                    equalVolume = (equalVolume + m.toFloat() / maxM).coerceIn(0f, 1f)
                    setVol(AudioManager.STREAM_MUSIC, 0)
                }
                val maxS = maxOf(1, am.getStreamMaxVolume(localStream))
                val want = maxOf(1, (equalVolume * maxS).roundToInt())
                if (am.getStreamVolume(localStream) != want) setVol(localStream, want)
                local.extraDelayMs = hostDelayMs
                localBufMs = local.bufMs
            }
            if (!equalMode && applied) { restore(); if (equalInfo.startsWith("Eşit mod")) equalInfo = "" }
            try { Thread.sleep(100) } catch (_: InterruptedException) {}
        }
    }

    private fun restore() {
        if (!applied) return
        applied = false
        local.stop()
        val maxM = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        val back = if (equalVolume >= 0) (equalVolume * maxM).roundToInt() else savedMusic
        setVol(AudioManager.STREAM_MUSIC, back)
        setVol(localStream, savedVoice)
    }

    private fun setVol(stream: Int, v: Int) {
        try { am.setStreamVolume(stream, v, 0) } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val mp = projection ?: return
        val s = sock ?: return
        val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(P.SR)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val min = AudioRecord.getMinBufferSize(P.SR, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(min, P.PAYLOAD * 4))
            .setAudioPlaybackCaptureConfig(cfg)
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            error = "Ses yakalama başlatılamadı"
            rec.release(); stopSelf(); return
        }

        val maxM = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        val pkt = ByteArray(P.HDR + P.PAYLOAD)
        var seq = 0
        var n = 0
        var vol = 255

        rec.startRecording()
        try {
            while (alive) {
                var off = 0
                while (off < P.PAYLOAD && alive) {
                    val r = rec.read(pkt, P.HDR + off, P.PAYLOAD - off)
                    if (r < 0) throw IOException("Ses yakalama hatası ($r)")
                    off += r
                }
                if (!alive) break
                if (n++ % 20 == 0) {
                    // Eşit modda medya sesi 0'dır; dinleyiciye 0 değil, eşit mod sesi gider
                    vol = if (applied || equalMode) {
                        val e = if (equalVolume >= 0) equalVolume else savedMusic.toFloat() / maxM
                        (e.coerceIn(0f, 1f) * 255).roundToInt()
                    } else am.getStreamVolume(AudioManager.STREAM_MUSIC) * 255 / maxM
                }

                var peak = 0
                var i = P.HDR
                while (i < pkt.size - 1) {
                    val v = abs(((pkt[i + 1].toInt() shl 8) or (pkt[i].toInt() and 0xff)).toShort().toInt())
                    if (v > peak) peak = v
                    i += 16
                }
                level = peak / 32768f

                if (applied) local.feed(pkt.copyOfRange(P.HDR, P.HDR + P.PAYLOAD))

                val d = hostDelayMs
                pkt[0] = 'A'.code.toByte()
                pkt[1] = (seq ushr 24).toByte(); pkt[2] = (seq ushr 16).toByte()
                pkt[3] = (seq ushr 8).toByte(); pkt[4] = seq.toByte()
                pkt[5] = vol.toByte()
                pkt[6] = ((if (clicking) 1 else 0) or (if (applied) 2 else 0)).toByte()
                pkt[7] = (d shr 8).toByte(); pkt[8] = d.toByte()
                seq++

                for (a in clients.keys) {
                    try { s.send(DatagramPacket(pkt, pkt.size, a)) } catch (_: Exception) {}
                }
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
    }

    /**
     * Test / otomatik eşitleme tıkları: saniyede bir, 1000 Hz, 30 ms.
     * Normal bir medya uygulaması gibi çalınır, yani TikTok sesiyle tamamen aynı yoldan gider.
     */
    private fun clickLoop() {
        val chunk = 480
        val buf = ByteArray(chunk * 4)
        var pos = 0L
        var track: AudioTrack? = null
        try {
            while (alive) {
                if (!clicking) {
                    track?.let { try { it.stop() } catch (_: Exception) {}; it.release() }
                    track = null; pos = 0
                    try { Thread.sleep(50) } catch (_: InterruptedException) {}
                    continue
                }
                val tr = track ?: clickTrack().also { track = it }
                for (i in 0 until chunk) {
                    val ph = ((pos + i) % P.SR).toInt()
                    val v = if (ph < 1440) (sin(2 * PI * 1000.0 * ph / P.SR) * 0.6 * (1 - ph / 1440.0) * 32767).toInt() else 0
                    val o = i * 4
                    buf[o] = v.toByte(); buf[o + 1] = (v shr 8).toByte()
                    buf[o + 2] = v.toByte(); buf[o + 3] = (v shr 8).toByte()
                }
                pos += chunk
                tr.write(buf, 0, buf.size)
            }
        } finally {
            track?.release()
        }
    }

    private fun clickTrack(): AudioTrack {
        val min = AudioTrack.getMinBufferSize(P.SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(P.SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(maxOf(min, 480 * 4 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }
    }

    override fun onDestroy() {
        alive = false
        running = false
        try { if (::am.isInitialized) restore() } catch (_: Exception) {}
        testMode = false
        calibUntil = 0L
        clientCount = 0
        level = 0f
        try { sock?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
