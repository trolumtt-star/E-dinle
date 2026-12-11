package com.esdinle.app

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * Gelen 5 ms'lik ses paketlerini küçük, kendini ayarlayan bir tamponla çalar.
 * Hem dinleyici (ağdan gelen ses) hem yayıncının eşit modu (kendi sesini geciktirerek çalma) kullanır.
 */
class Player(private val usage: Int, private val device: AudioDeviceInfo? = null) {

    private val q = LinkedBlockingQueue<ByteArray>(400)
    @Volatile var extraDelayMs = 0
    @Volatile var lockedMs = 0
    @Volatile var jitterMs = 15
    @Volatile var trimDb = 0
    @Volatile var ring = false        // otomatik eşitlemede sesi farklı perdeye kaydır
    @Volatile var bufMs = 0
    @Volatile var lastFeed = 0L
    /** Sesin gerçekten gittiği cihazın türü (-1: henüz belli değil) */
    @Volatile var routedType = -1
    @Volatile private var alive = false

    fun feed(b: ByteArray) {
        q.offer(b)
        lastFeed = SystemClock.elapsedRealtime()
    }

    fun start() {
        if (alive) return
        alive = true
        val t = Thread { try { loop() } catch (_: Exception) {} }
        t.priority = Thread.MAX_PRIORITY
        t.start()
    }

    fun stop() {
        alive = false
        q.clear()
    }

    /** Şu anki toplam hedef tampon (ms). */
    fun targetMs() = maxOf(jitterMs, lockedMs) + extraDelayMs

    private fun loop() {
        val min = AudioTrack.getMinBufferSize(P.SR, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(P.SR).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setBufferSizeInBytes(maxOf(min, P.PAYLOAD * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (android.os.Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        val t = builder.build()
        if (device != null) t.setPreferredDevice(device)
        t.play()
        var routeCheck = 0

        val silence = ByteArray(P.PAYLOAD)
        val trackMs = t.bufferSizeInFrames * 1000 / P.SR
        val carrier = DoubleArray(32) { sin(2 * PI * it / 32.0) }   // 1500 Hz
        var carrierPos = 0
        jitterMs = 15
        var primed = false
        var over = 0
        var lastUnder = SystemClock.elapsedRealtime()
        var lastDec = lastUnder
        var gainDb = Int.MIN_VALUE
        var gain = 1.0

        try {
            while (alive) {
                if (routeCheck++ % 20 == 0) routedType = t.routedDevice?.type ?: -1
                val now = SystemClock.elapsedRealtime()
                val target = maxOf(1, (targetMs() + P.PKT_MS - 1) / P.PKT_MS)
                val n = q.size
                bufMs = n * P.PKT_MS + trackMs

                if (!primed) {
                    if (n >= target) primed = true
                    else { t.write(silence, 0, P.PAYLOAD); continue }
                }
                // Sürekli fazla birikiyorsa bir paket atla (iki cihazın saat farkı)
                if (n > target + 1) over++ else over = 0
                if (n > target + 6 || over > 40) { q.poll(); over = 0; continue }

                val pkt = q.poll()
                if (pkt == null) {
                    if (now - lastFeed < 1000) { jitterMs = minOf(200, jitterMs + 5); lastUnder = now }
                    primed = false
                    t.write(silence, 0, P.PAYLOAD)
                    continue
                }

                if (trimDb != gainDb) { gainDb = trimDb; gain = 10.0.pow(gainDb / 20.0) }
                if (gainDb != 0 || ring) {
                    var i = 0
                    while (i < pkt.size - 3) {
                        val m = if (ring) carrier[carrierPos].also { carrierPos = (carrierPos + 1) and 31 } * gain else gain
                        for (c in 0..1) {
                            val k = i + c * 2
                            val s = ((pkt[k + 1].toInt() shl 8) or (pkt[k].toInt() and 0xff)).toShort().toInt()
                            val v = (s * m).toInt().coerceIn(-32768, 32767)
                            pkt[k] = v.toByte(); pkt[k + 1] = (v shr 8).toByte()
                        }
                        i += 4
                    }
                }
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
}
