package com.esdinle.app

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.pow

/**
 * Dinleyici: yayıncıyı bulur, sesi alır ve olabildiğince küçük, kendini ayarlayan
 * bir tamponla kulaklığa çalar.
 */
class ClientService : Service() {

    companion object {
        const val EXTRA_HOST = "host"
        @Volatile var running = false
        @Volatile var status = "Durdu"
        @Volatile var hostName = ""
        @Volatile var hostIp = ""
        @Volatile var bufMs = 0
        @Volatile var rttMs = -1
        @Volatile var lossPct = 0f
        @Volatile var extraDelayMs = 0
        @Volatile var trimDb = 0
        @Volatile var syncVolume = true
    }

    @Volatile private var alive = false
    @Volatile private var host: InetAddress? = null
    @Volatile private var lastAudio = 0L
    @Volatile private var lastVol = -1
    private val q = LinkedBlockingQueue<ByteArray>(400)
    private var sock: DatagramSocket? = null
    private var beaconSock: DatagramSocket? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var mcLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (alive) return START_NOT_STICKY
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        ServiceCompat.startForeground(this, 2, P.notif(this, "Yayın dinleniyor"), type)

        val manual = intent?.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
        alive = true; running = true
        status = "Yayıncı aranıyor…"; hostName = ""; hostIp = ""; rttMs = -1; lossPct = 0f
        wifiLock = P.wifiLock(this)
        wakeLock = P.wakeLock(this)
        mcLock = try {
            applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("esdinle").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { null }

        sock = DatagramSocket()
        if (manual.isNotEmpty()) spawn {
            try { host = InetAddress.getByName(manual); hostIp = manual } catch (e: Exception) { status = "IP adresi geçersiz" }
        } else spawn { discoverLoop() }
        spawn { recvLoop() }
        spawn { helloLoop() }
        spawn { playLoop() }
        return START_NOT_STICKY
    }

    private fun spawn(f: () -> Unit) {
        val t = Thread { try { f() } catch (_: Exception) {} }
        t.priority = Thread.MAX_PRIORITY
        t.start()
    }

    private fun discoverLoop() {
        val s = DatagramSocket(null)
        beaconSock = s
        s.reuseAddress = true
        s.broadcast = true
        s.bind(InetSocketAddress(P.BEACON_PORT))
        val b = ByteArray(256)
        val p = DatagramPacket(b, b.size)
        while (alive) {
            p.length = b.size
            s.receive(p)
            val txt = String(b, 0, p.length)
            if (!txt.startsWith(P.BEACON)) continue
            val now = SystemClock.elapsedRealtime()
            val cur = host
            if (cur == null || (cur != p.address && now - lastAudio > 3000)) {
                host = p.address
                hostIp = p.address.hostAddress ?: ""
                hostName = txt.removePrefix(P.BEACON)
            } else if (cur == p.address) {
                hostName = txt.removePrefix(P.BEACON)
            }
        }
    }

    private fun helloLoop() {
        val s = sock ?: return
        val hello = byteArrayOf('H'.code.toByte())
        val ping = ByteArray(9)
        while (alive) {
            val h = host
            if (h != null) {
                try {
                    s.send(DatagramPacket(hello, 1, h, P.AUDIO_PORT))
                    val t = System.nanoTime()
                    ping[0] = 'P'.code.toByte()
                    for (i in 0 until 8) ping[1 + i] = (t ushr (56 - 8 * i)).toByte()
                    s.send(DatagramPacket(ping, 9, h, P.AUDIO_PORT))
                } catch (_: Exception) {}
            }
            val now = SystemClock.elapsedRealtime()
            status = when {
                h == null -> "Yayıncı aranıyor…"
                now - lastAudio > 2000 -> "Bağlanıyor…"
                else -> "Bağlı"
            }
            try { Thread.sleep(500) } catch (_: InterruptedException) {}
        }
    }

    private fun recvLoop() {
        val s = sock ?: return
        val am = getSystemService(AudioManager::class.java)
        val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val b = ByteArray(2048)
        val p = DatagramPacket(b, b.size)
        var expected = -1
        var lost = 0L
        var got = 0L
        while (alive) {
            p.length = b.size
            s.receive(p)
            if (p.length < 1) continue
            when (b[0]) {
                'A'.code.toByte() -> {
                    if (p.length != P.HDR + P.PAYLOAD) continue
                    val h = host
                    if (h != null && h != p.address) continue
                    val seq = ((b[1].toInt() and 0xff) shl 24) or ((b[2].toInt() and 0xff) shl 16) or
                        ((b[3].toInt() and 0xff) shl 8) or (b[4].toInt() and 0xff)
                    if (expected >= 0) {
                        if (seq < expected && expected - seq < 1000) continue  // geç gelen paket
                        if (seq > expected && seq - expected < 1000) lost += (seq - expected)
                    }
                    expected = seq + 1
                    got++
                    if (got + lost > 4000) { got /= 2; lost /= 2 }
                    lossPct = if (got + lost > 0) lost * 100f / (got + lost) else 0f

                    val vol = b[5].toInt() and 0xff
                    if (syncVolume) {
                        if (vol != lastVol) {
                            lastVol = vol
                            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, (vol * maxV + 127) / 255, 0) } catch (_: Exception) {}
                        }
                    } else lastVol = -1

                    q.offer(b.copyOfRange(P.HDR, P.HDR + P.PAYLOAD))
                    lastAudio = SystemClock.elapsedRealtime()
                }
                'Q'.code.toByte() -> {
                    if (p.length < 9) continue
                    var t = 0L
                    for (i in 1..8) t = (t shl 8) or (b[i].toLong() and 0xff)
                    rttMs = ((System.nanoTime() - t) / 1_000_000).toInt()
                }
            }
        }
    }

    /**
     * Çalma döngüsü. Tampon başta ~15 ms; kesinti olursa biraz büyür,
     * uzun süre sorunsuz giderse yine küçülür. Fazla birikirse eski paketleri atar.
     */
    private fun playLoop() {
        val min = AudioTrack.getMinBufferSize(P.SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(P.SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(maxOf(min, P.PAYLOAD * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        val t = builder.build()
        t.play()

        val silence = ByteArray(P.PAYLOAD)
        val trackMs = t.bufferSizeInFrames * 1000 / P.SR
        var jitterMs = 15
        var primed = false
        var lastUnder = SystemClock.elapsedRealtime()
        var lastDec = lastUnder
        var gainDb = Int.MIN_VALUE
        var gain = 1.0

        try {
            while (alive) {
                val now = SystemClock.elapsedRealtime()
                val target = maxOf(1, (jitterMs + extraDelayMs + P.PKT_MS - 1) / P.PKT_MS)
                val n = q.size
                bufMs = n * P.PKT_MS + trackMs

                if (!primed) {
                    if (n >= target) primed = true
                    else { t.write(silence, 0, P.PAYLOAD); continue }
                }
                if (n > target + 3) { q.poll(); continue }   // birikmiş: yetiş

                val pkt = q.poll()
                if (pkt == null) {
                    if (now - lastAudio < 1000) { jitterMs = minOf(200, jitterMs + 5); lastUnder = now }
                    primed = false
                    t.write(silence, 0, P.PAYLOAD)
                    continue
                }

                if (trimDb != gainDb) { gainDb = trimDb; gain = 10.0.pow(gainDb / 20.0) }
                if (gainDb != 0) applyGain(pkt, gain)
                t.write(pkt, 0, P.PAYLOAD)

                if (now - lastUnder > 8000 && now - lastDec > 2000 && jitterMs > 8) {
                    jitterMs -= 1; lastDec = now
                }
            }
        } finally {
            try { t.stop() } catch (_: Exception) {}
            t.release()
        }
    }

    private fun applyGain(b: ByteArray, g: Double) {
        var i = 0
        while (i < b.size - 1) {
            val s = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt()
            val v = (s * g).toInt().coerceIn(-32768, 32767)
            b[i] = v.toByte(); b[i + 1] = (v shr 8).toByte()
            i += 2
        }
    }

    override fun onDestroy() {
        alive = false
        running = false
        status = "Durdu"
        try { sock?.close() } catch (_: Exception) {}
        try { beaconSock?.close() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        try { mcLock?.release() } catch (_: Exception) {}
        q.clear()
        super.onDestroy()
    }
}
