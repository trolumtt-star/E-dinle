package com.esdinle.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private val bg = Color.parseColor("#0F2589")
    private val card = Color.parseColor("#1D3FD8")
    private val coral = Color.parseColor("#FF6B4A")
    private val soft = Color.parseColor("#C9D4FF")

    private lateinit var prefs: SharedPreferences
    private lateinit var startPanel: LinearLayout
    private lateinit var hostPanel: LinearLayout
    private lateinit var clientPanel: LinearLayout
    private lateinit var hostText: TextView
    private lateinit var clientText: TextView
    private lateinit var errText: TextView
    private lateinit var ipEdit: EditText
    private lateinit var delayLabel: TextView
    private lateinit var trimLabel: TextView
    private lateinit var testSwitch: Switch
    private lateinit var delaySeek: SeekBar
    private lateinit var calibText: TextView
    private lateinit var calibBtn: Button
    private var seenCalib = 0
    private lateinit var equalSwitch: Switch
    private lateinit var equalBox: LinearLayout
    private lateinit var equalInfoText: TextView
    private lateinit var hostVolLabel: TextView
    private lateinit var hostVolSeek: SeekBar
    private lateinit var hostDelayLabel: TextView
    private lateinit var hostDelaySeek: SeekBar
    private var seenHostDelay = -1
    private lateinit var updText: TextView
    private lateinit var updBtn: Button
    private var pendingCalib = false
    private val ui = Handler(Looper.getMainLooper())
    private var pendingHost = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = bg
        prefs = getSharedPreferences("esdinle", MODE_PRIVATE)
        ClientService.extraDelayMs = prefs.getInt("delay", 0)
        ClientService.trimDb = prefs.getInt("trim", 0)
        ClientService.syncVolume = prefs.getBoolean("sync", true)
        setContentView(build())
        ui.post(tick)
        Updater.check(this, quiet = true)
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        super.onDestroy()
    }

    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 300) }
    }

    // ---------- arayüz ----------

    private fun text(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun button(s: String, fill: Int, ink: Int, onClick: () -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; textSize = 18f; setTextColor(ink)
        typeface = Typeface.DEFAULT_BOLD
        background = GradientDrawable().apply { setColor(fill); cornerRadius = dp(16).toFloat() }
        minHeight = dp(64)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(card); cornerRadius = dp(20).toFloat() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) }
    }

    private fun seek(max: Int, value: Int, onChange: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max; progress = value
        setPadding(dp(8), dp(12), dp(8), dp(12))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { onChange(p) }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun build(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(40))
        }
        col.addView(text("Eş Dinle", 36f, bold = true))
        col.addView(text("Telefonda çalan sesi başka telefonlara anında gönder.", 16f, soft))
        errText = text("", 15f, coral).apply { visibility = View.GONE }
        col.addView(errText)

        // Başlangıç
        startPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        startPanel.addView(button("Sesimi paylaş  (Yayıncı)", coral, Color.WHITE) { startHost() })
        startPanel.addView(text("TikTok, YouTube, Spotify… bu telefonda çalan her şey diğer telefona gider.", 14f, soft))
        startPanel.addView(button("Dinle  (Dinleyici)", Color.WHITE, bg) { startClient() })
        ipEdit = EditText(this).apply {
            hint = "Yayıncı IP (boş bırak, kendisi bulur)"
            setHintTextColor(soft); setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_PHONE
            setText(prefs.getString("ip", ""))
        }
        startPanel.addView(ipEdit)
        val tips = panel()
        tips.addView(text("En düşük gecikme için", 17f, bold = true))
        tips.addView(text(
            "1. Yayıncı telefonda Kişisel erişim noktası (hotspot) aç.\n" +
            "2. Dinleyici telefon o Wi-Fi'ye bağlansın.\n" +
            "Ses internete çıkmaz, iki telefon arasında doğrudan gider, internet kotası da harcanmaz.\n" +
            "İkisi de aynı ev Wi-Fi'sindeyse de olur.", 14f, soft))
        startPanel.addView(tips)
        col.addView(startPanel)

        // Yayıncı paneli
        hostPanel = panel()
        hostPanel.addView(text("Yayın açık", 22f, bold = true))
        hostText = text("", 15f, soft)
        hostPanel.addView(hostText)
        testSwitch = Switch(this).apply {
            text = "Tık testi (kulakla kontrol için)"
            setTextColor(Color.WHITE); textSize = 15f
            setPadding(0, dp(10), 0, dp(10))
            setOnCheckedChangeListener { _, on -> HostService.testMode = on }
        }
        equalSwitch = Switch(this).apply {
            text = "Eşit mod: iki kulaklık tam aynı"
            setTextColor(Color.WHITE); textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, dp(4))
            isChecked = HostService.equalMode
            setOnCheckedChangeListener { _, on ->
                if (on && !HostService.equalMode) HostService.equalInfo = ""
                HostService.equalMode = on
                prefs.edit().putBoolean("equal", on).apply()
            }
        }
        hostPanel.addView(equalSwitch)
        equalInfoText = text("", 15f, Color.WHITE, bold = true)
        hostPanel.addView(equalInfoText)
        hostPanel.addView(text("Açıkken bu telefonun sesi de uygulamadan geçer ve diğer kulaklıkla aynı ana kadar bekletilir. Video sesin biraz önünde oynar ama iki kulaklık aynı anda duyar. Sonra dinleyicide ‘Otomatik eşitle’ye basın.", 13f, soft))
        equalBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        hostVolLabel = text("", 15f, bold = true)
        equalBox.addView(hostVolLabel)
        hostVolSeek = seek(100, 50) { p ->
            if (HostService.equalMode) HostService.equalVolume = p / 100f
            hostVolLabel.text = "Ses: %$p"
        }
        equalBox.addView(hostVolSeek)
        hostDelayLabel = text("", 15f, bold = true)
        equalBox.addView(hostDelayLabel)
        hostDelaySeek = seek(160, 0) { p ->
            if (p != HostService.hostDelayMs / 5) {
                HostService.hostDelayMs = p * 5
                prefs.edit().putInt("hostDelay", p * 5).apply()
            }
            hostDelayLabel.text = "Bu telefonun gecikmesi: ${HostService.hostDelayMs} ms"
        }
        equalBox.addView(hostDelaySeek)
        equalBox.addView(text("Otomatik eşitleme bunu kendisi ayarlar. Eşit modda ses tuşları yerine buradaki ses ayarını kullan.", 13f, soft))
        val abs = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply { setColor(bg); cornerRadius = dp(14).toFloat() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        }
        abs.addView(text("Bu telefonun kulaklığı tamamen sessiz mi?", 16f, bold = true))
        abs.addView(text(
            "Kulaklık telefonun medya sesini takip ediyor (mutlak ses). Eşit mod medya sesini 0 yapınca kulaklık da kendini kapatıyor. Bir kereliğine şunu yap:\n\n" +
            "1. Geliştirici seçeneklerini aç: Ayarlar → Telefon hakkında → (Oppo: Sürüm) ‘Yapım numarası’na, (Redmi: ‘MIUI/HyperOS sürümü’ne) 7 kez dokun.\n" +
            "2. Aşağıdaki düğmeyle Geliştirici seçeneklerine gir.\n" +
            "3. ‘Mutlak ses düzeyini devre dışı bırak’ı aç.\n" +
            "4. Bluetooth'u kapatıp aç, eşit modu tekrar aç.", 14f, soft))
        abs.addView(button("Geliştirici seçeneklerini aç", Color.WHITE, bg) { openDev() })
        equalBox.addView(abs)
        hostPanel.addView(equalBox)
        hostPanel.addView(testSwitch)
        hostPanel.addView(text("Testte iki kulaklıktan da saniyede bir tık gelir. Tıklar üst üste biniyorsa eşitsiniz. Test sırasında videoyu durdur.", 13f, soft))
        hostPanel.addView(button("Paylaşımı durdur", Color.WHITE, bg) {
            stopService(Intent(this, HostService::class.java))
            testSwitch.isChecked = false
        })
        hostPanel.visibility = View.GONE
        col.addView(hostPanel)

        // Dinleyici paneli
        clientPanel = panel()
        clientText = text("", 16f, Color.WHITE)
        clientPanel.addView(clientText)

        calibBtn = button("Otomatik eşitle", coral, Color.WHITE) { startCalib() }
        clientPanel.addView(calibBtn)
        clientPanel.addView(text("Videoyu durdur. İki kulaklığı da (ikisi de takılıyken kulaktan çıkarıp) bu telefonun alt kısmına, mikrofona yakın tut. Telefon 10 saniye dinler, farkı ölçer, ayarı kendisi yapar.", 13f, soft))
        calibText = text("", 15f, Color.WHITE, bold = true)
        clientPanel.addView(calibText)

        delayLabel = text("", 15f, bold = true)
        clientPanel.addView(delayLabel)
        delaySeek = seek(100, ClientService.extraDelayMs / 5) { p ->
            if (p != ClientService.extraDelayMs / 5) {
                ClientService.extraDelayMs = p * 5
                prefs.edit().putInt("delay", p * 5).apply()
            }
            labels()
        }
        clientPanel.addView(delaySeek)
        clientPanel.addView(text("Bu kulaklık yayıncınınkinden önde gidiyorsa artır. 0 = mümkün olan en hızlı.", 13f, soft))

        trimLabel = text("", 15f, bold = true)
        clientPanel.addView(trimLabel)
        clientPanel.addView(seek(24, ClientService.trimDb + 12) { p ->
            ClientService.trimDb = p - 12
            prefs.edit().putInt("trim", p - 12).apply(); labels()
        })
        clientPanel.addView(text("Bu kulaklık diğerinden kısık ya da yüksek geliyorsa buradan eşitle.", 13f, soft))

        clientPanel.addView(Switch(this).apply {
            text = "Ses seviyesi yayıncıyı takip etsin"
            setTextColor(Color.WHITE); textSize = 15f
            isChecked = ClientService.syncVolume
            setPadding(0, dp(10), 0, dp(10))
            setOnCheckedChangeListener { _, on ->
                ClientService.syncVolume = on
                prefs.edit().putBoolean("sync", on).apply()
            }
        })
        clientPanel.addView(text("Açıkken yayıncı telefonun sesini açıp kısınca bu telefon da aynı seviyeye gelir.", 13f, soft))
        clientPanel.addView(button("Dinlemeyi durdur", Color.WHITE, bg) {
            stopService(Intent(this, ClientService::class.java))
        })
        clientPanel.visibility = View.GONE
        col.addView(clientPanel)

        val upd = panel()
        upd.addView(text("Sürüm ${Updater.currentName(this)}", 15f, soft))
        updText = text("", 15f, Color.WHITE)
        upd.addView(updText)
        updBtn = button("Güncellemeleri denetle", Color.WHITE, bg) {
            if (Updater.hasUpdate) Updater.install(this) else Updater.check(this)
        }
        upd.addView(updBtn)
        col.addView(upd)

        HostService.hostDelayMs = prefs.getInt("hostDelay", 0)
        HostService.equalMode = prefs.getBoolean("equal", false)
        equalSwitch.isChecked = HostService.equalMode
        labels()
        return ScrollView(this).apply {
            setBackgroundColor(bg)
            isFillViewport = true
            addView(col)
        }
    }

    private fun labels() {
        delayLabel.text = "Ek gecikme: ${ClientService.extraDelayMs} ms"
        val t = ClientService.trimDb
        trimLabel.text = "Ses dengesi: ${if (t > 0) "+" else ""}$t dB"
    }

    private fun refresh() {
        val host = HostService.running
        val client = ClientService.running
        startPanel.visibility = if (host || client) View.GONE else View.VISIBLE
        hostPanel.visibility = if (host) View.VISIBLE else View.GONE
        clientPanel.visibility = if (client) View.VISIBLE else View.GONE

        val err = HostService.error
        errText.visibility = if (err != null && !host) View.VISIBLE else View.GONE
        errText.text = err ?: ""

        updText.text = Updater.status
        updText.visibility = if (Updater.status.isEmpty()) View.GONE else View.VISIBLE
        updBtn.text = if (Updater.hasUpdate) "Güncelle (${Updater.latestName})" else "Güncellemeleri denetle"
        updBtn.isEnabled = !Updater.busy
        updBtn.alpha = if (Updater.busy) 0.5f else 1f

        if (host) {
            if (equalSwitch.isChecked != HostService.equalMode) equalSwitch.isChecked = HostService.equalMode
            equalInfoText.text = HostService.equalInfo
            equalInfoText.visibility = if (HostService.equalInfo.isEmpty()) View.GONE else View.VISIBLE
            equalBox.visibility = if (HostService.equalMode) View.VISIBLE else View.GONE
            if (HostService.equalVolume >= 0 && !hostVolSeek.isPressed) {
                val v = (HostService.equalVolume * 100).toInt()
                if (hostVolSeek.progress != v) hostVolSeek.progress = v
                hostVolLabel.text = "Ses: %$v"
            }
            if (HostService.hostDelayVersion != seenHostDelay) {
                seenHostDelay = HostService.hostDelayVersion
                prefs.edit().putInt("hostDelay", HostService.hostDelayMs).apply()
                hostDelaySeek.progress = HostService.hostDelayMs / 5
                hostDelayLabel.text = "Bu telefonun gecikmesi: ${HostService.hostDelayMs} ms"
            }
            val bars = (HostService.level * 20).toInt().coerceIn(0, 20)
            hostText.text =
                "Bağlı dinleyici: ${HostService.clientCount}\n" +
                "Bu telefonun IP'si: ${P.ipv4List().joinToString(", ").ifEmpty { "—" }}\n" +
                "Ses: " + "▮".repeat(bars) + "▯".repeat(20 - bars) +
                (if (HostService.equalMode) "\nEşit mod açık • bu telefon ${HostService.hostDelayMs} ms bekletiyor" else "") +
                (if (HostService.clientCount == 0) "\n\nDinleyici telefonda ‘Dinle’ye bas." else "")
        }
        if (client) {
            calibBtn.isEnabled = !ClientService.calibrating
            calibBtn.alpha = if (ClientService.calibrating) 0.5f else 1f
            calibText.text = ClientService.calibText
            if (ClientService.calibVersion != seenCalib) {
                seenCalib = ClientService.calibVersion
                prefs.edit().putInt("delay", ClientService.extraDelayMs).apply()
                delaySeek.progress = ClientService.extraDelayMs / 5
                labels()
            }
            val rtt = ClientService.rttMs
            val net = if (rtt >= 0) rtt / 2 else 0
            val total = ClientService.bufMs + net
            clientText.text =
                "${ClientService.status}" +
                (if (ClientService.hostName.isNotEmpty()) "  •  ${ClientService.hostName}" else "") +
                (if (ClientService.hostIp.isNotEmpty()) "\n${ClientService.hostIp}" else "") +
                (if (ClientService.status == "Bağlı")
                    "\nGecikme ≈ $total ms  (ağ ${net} ms, tampon ${ClientService.bufMs} ms)" +
                    "\nPaket kaybı: %${"%.1f".format(ClientService.lossPct)}" +
                    (if (ClientService.hostEqual) "\nYayıncıda eşit mod açık" else "\nYayıncıda eşit mod kapalı")
                else "")
        }
    }

    // ---------- yayıncı ----------

    private fun startHost() {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Ses paylaşımı Android 10 ve üstünde çalışır. Bu telefon dinleyici olabilir.", Toast.LENGTH_LONG).show()
            return
        }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) {
            pendingHost = true
            requestPermissions(need.toTypedArray(), 1)
        } else askProjection()
    }

    private fun askProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val i = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(i, 2)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 4 && pendingCalib) {
            pendingCalib = false
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                ClientService.calibRequested = true
            else Toast.makeText(this, "Otomatik eşitleme için mikrofon izni gerekli (10 saniyelik ölçüm, kayıt saklanmaz).", Toast.LENGTH_LONG).show()
        }
        if (code == 1 && pendingHost) {
            pendingHost = false
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askProjection()
            else Toast.makeText(this, "Ses kaydı izni gerekli: sadece telefonun kendi çaldığı sesi yakalamak için. Mikrofon kullanılmaz.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 2) return
        if (resultCode == RESULT_OK && data != null) {
            HostService.error = null
            val i = Intent(this, HostService::class.java)
                .putExtra(HostService.EXTRA_CODE, resultCode)
                .putExtra(HostService.EXTRA_DATA, data)
            ContextCompat.startForegroundService(this, i)
        } else {
            Toast.makeText(this, "Paylaşım izni verilmedi", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openDev() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (e: Exception) {
            Toast.makeText(this, "Önce geliştirici seçeneklerini aç (Telefon hakkında → yapım numarasına 7 kez dokun).", Toast.LENGTH_LONG).show()
            try { startActivity(Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS)) } catch (_: Exception) {}
        }
    }

    // ---------- dinleyici ----------

    private fun startCalib() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingCalib = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 4)
            return
        }
        ClientService.calibText = "Başlıyor…"
        ClientService.calibRequested = true
    }

    private fun startClient() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
        val ip = ipEdit.text.toString().trim()
        prefs.edit().putString("ip", ip).apply()
        val i = Intent(this, ClientService::class.java).putExtra(ClientService.EXTRA_HOST, ip)
        ContextCompat.startForegroundService(this, i)
    }
}
