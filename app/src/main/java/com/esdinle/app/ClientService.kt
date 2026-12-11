package com.esdinle.app

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/** Dinleyici: yayıncıyı bulur, sesi alır, kulaklığa çalar, gerekirse otomatik eşitler. */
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
        @Volatile var hostEqual = false
        @Volatile var hostDelayMs = 0
        @Volatile var calibRequested = false
        @Volatile var calibrating = false
        @Volatile var calibText = ""
        @Volatile var calibVersion = 0
    }

    @Volatile private var alive = false
    @Volatile private var host: InetAddress? = null
    @Volatile private var lastAudio = 0L
    @Volatile private var lastVol = -1
    private val player = Player(AudioAttributes.USAGE_MEDIA)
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
        status = "Yayıncı aranıyor…"; hostName = ""; hostIp = ""; rttMs = -1; lossPct = 0f; calibText = ""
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
        player.start()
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

    private fun send(b: ByteArray) {
        val h = host ?: return
        try { sock?.send(DatagramPacket(b, b.size, h, P.AUDIO_PORT)) } catch (_: Exception) {}
    }

    private fun helloLoop() {
        val ping = ByteArray(9)
        while (alive) {
            if (host != null) {
                send(byteArrayOf('H'.code.toByte()))
                val t = System.nanoTime()
                ping[0] = 'P'.code.toByte()
                for (i in 0 until 8) ping[1 + i] = (t ushr (56 - 8 * i)).toByte()
                send(ping)
            }
            // Ayarları oynatıcıya aktar
            player.extraDelayMs = extraDelayMs
            player.trimDb = trimDb
            bufMs = player.bufMs

            if (calibRequested && !calibrating) {
                calibRequested = false
                calibrating = true
                spawn { try { calibrate() } finally { calibrating = false; player.ring = false; calibVersion++ } }
            }
            val now = SystemClock.elapsedRealtime()
            status = when {
                host == null -> "Yayıncı aranıyor…"
                now - lastAudio > 2000 -> "Bağlanıyor…"
                else -> "Bağlı"
            }
            try { Thread.sleep(250) } catch (_: InterruptedException) {}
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
                        if (seq < expected && expected - seq < 1000) continue
                        if (seq > expected && seq - expected < 1000) lost += (seq - expected)
                    }
                    expected = seq + 1
                    got++
                    if (got + lost > 4000) { got /= 2; lost /= 2 }
                    lossPct = if (got + lost > 0) lost * 100f / (got + lost) else 0f

                    hostEqual = (b[6].toInt() and 2) != 0
                    hostDelayMs = ((b[7].toInt() and 0xff) shl 8) or (b[8].toInt() and 0xff)

                    val vol = b[5].toInt() and 0xff
                    // Yayıncıdan gelen 0 bu telefonu susturmasın (en az %10)
                    if (syncVolume && vol >= 26) {
                        if (vol != lastVol) {
                            lastVol = vol
                            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, (vol * maxV + 127) / 255, 0) } catch (_: Exception) {}
                        }
                    } else lastVol = -1

                    player.feed(b.copyOfRange(P.HDR, P.HDR + P.PAYLOAD))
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
     * Otomatik eşitleme. Yayıncı saniyede bir 1000 Hz tık çalar. Bu telefon aynı tıkı 2500 Hz'e
     * kaydırarak çalar. Mikrofon iki kulaklığı birlikte dinler ve aradaki farkı ölçer.
     * Bu kulaklık öndeyse bu telefonu, geride ise (eşit modda) yayıncıyı geciktirir.
     */
    @SuppressLint("MissingPermission")
    private fun calibrate() {
        if (host == null || SystemClock.elapsedRealtime() - lastAudio > 2000) {
            calibText = "Önce yayıncıya bağlan."; return
        }
        calibText = "Ölçülüyor… İki kulaklığı da bu telefonun mikrofonuna yakın tut (10 sn)."
        repeat(3) { send(byteArrayOf('C'.code.toByte())) }
        player.ring = true
        val base = player.targetMs()

        val total = P.SR * 10
        val min = AudioRecord.getMinBufferSize(P.SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, P.SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 9600))
        } catch (e: Exception) { null }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release(); calibText = "Mikrofon açılamadı. Ses kaydı iznini kontrol et."; return
        }
        val x = ShortArray(total)
        var n = 0
        rec.startRecording()
        try {
            while (n < total && alive) {
                val r = rec.read(x, n, minOf(4800, total - n))
                if (r <= 0) break
                n += r
            }
        } finally {
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
        player.ring = false
        if (n < total) { calibText = "Ölçüm yarıda kaldı."; return }

        val lag = analyze(x)
        if (lag == null) {
            calibText = "Tıklar duyulamadı. Videoyu durdur, iki kulaklığı da mikrofona iyice yaklaştır, sesi biraz aç ve tekrar dene."
            return
        }
        // lag > 0: bu kulaklık geride; lag < 0: önde
        player.lockedMs = player.jitterMs
        val extra = base - lag - player.lockedMs
        if (extra >= 0) {
            extraDelayMs = minOf(500, extra)
            player.extraDelayMs = extraDelayMs
            calibText = "Eşitlendi ✓  ${abs(lag)} ms fark düzeltildi."
            return
        }
        extraDelayMs = 0
        player.extraDelayMs = 0
        val late = -extra
        if (hostEqual) {
            val newHost = minOf(800, hostDelayMs + late)
            send(byteArrayOf('D'.code.toByte(), (newHost shr 8).toByte(), newHost.toByte()))
            send(byteArrayOf('D'.code.toByte(), (newHost shr 8).toByte(), newHost.toByte()))
            calibText = "Eşitlendi ✓  Yayıncının sesi $late ms geciktirildi, iki kulaklık aynı."
        } else {
            calibText = if (late <= 40) "Eşitlendi ✓  Kalan fark $late ms, kulakla duyulmaz."
            else "Bu kulaklık $late ms geride. Yayıncı telefonda ‘Eşit mod’u aç ve tekrar ölç; o zaman tam eşitlenir."
        }
    }

    /** İki perdenin tık başlangıçlarını bulur ve aradaki farkı (ms) döndürür. */
    private fun analyze(x: ShortArray): Int? {
        val hop = 48                   // 1 ms
        val win = 192                  // 4 ms: 500/1000/2500 Hz birbirine karışmaz
        val start = P.SR * 2
        val frames = (x.size - start - win) / hop
        if (frames < 2000) return null
        fun power(f: Double): DoubleArray {
            val k = 2 * cos(2 * PI * f / P.SR)
            return DoubleArray(frames) { fi ->
                var s1 = 0.0; var s2 = 0.0
                val o = start + fi * hop
                for (i in 0 until win) {
                    val s0 = x[o + i] + k * s1 - s2
                    s2 = s1; s1 = s0
                }
                s1 * s1 + s2 * s2 - k * s1 * s2
            }
        }
        val p1 = power(1000.0)   // yayıncının kulaklığı
        val p2 = power(2500.0)   // bu telefonun kulaklığı
        fun strong(p: DoubleArray): Boolean {
            val sorted = p.sortedArray()
            val med = sorted[sorted.size / 2].coerceAtLeast(1e-9)
            return sorted.last() > 25 * med
        }
        if (!strong(p1) || !strong(p2)) return null
        fun onset(p: DoubleArray): DoubleArray {
            val mx = p.max().coerceAtLeast(1e-9)
            return DoubleArray(p.size) { i -> if (i < 3) 0.0 else maxOf(0.0, (p[i] - p[i - 3]) / mx) }
        }
        val o1 = onset(p1)
        val o2 = onset(p2)
        var best = 0.0
        var bestLag = 0
        for (lag in -499..499) {
            var sum = 0.0
            val a = maxOf(0, -lag)
            val b = minOf(frames, frames - lag)
            for (i in a until b) sum += o1[i] * o2[i + lag]
            if (sum > best) { best = sum; bestLag = lag }
        }
        return if (best > 0) bestLag else null
    }

    override fun onDestroy() {
        alive = false
        running = false
        status = "Durdu"
        player.stop()
        try { sock?.close() } catch (_: Exception) {}
        try { beaconSock?.close() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        try { mcLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
