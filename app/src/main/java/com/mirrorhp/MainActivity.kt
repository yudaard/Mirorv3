package com.mirrorhp

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.MotionEvent
import android.view.View
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.integration.android.IntentIntegrator
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var shareClip: Button
    private lateinit var chat: Button
    private lateinit var screen: SurfaceView
    private lateinit var viewer: FrameLayout
    private val player = State.player
    private lateinit var panel: LinearLayout
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
    private lateinit var qr: ImageView
    private lateinit var allow: Button
    private lateinit var deny: Button
    private lateinit var stop: Button
    private lateinit var found: LinearLayout
    private var discovery: NsdManager.DiscoveryListener? = null
    @Volatile private var connecting = false
    @Volatile private var cancelled = false
    @Volatile private var pending: Socket? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val log = java.io.File(filesDir, "crash.txt")
        val old = Thread.getDefaultUncaughtExceptionHandler()
        if (old !is CrashLogger) Thread.setDefaultUncaughtExceptionHandler(CrashLogger(log, old))
        if (log.exists()) { showError(log.readText()); log.delete() }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        fun <T : View> add(v: T) = v.also { root.addView(it) }
        fun button(text: String, action: () -> Unit) =
            add(Button(this).apply { this.text = text; setOnClickListener { action() } })

        status = add(TextView(this).apply { textSize = 18f })
        allow = button("Izinkan") {
            State.asking = false; render()
            safe { startActivityForResult(getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .createScreenCaptureIntent(), 2) }
        }
        deny = button("Tolak") { State.asking = false; State.answer.offer(false); render() }
        button("Jadikan HP ini target") {
            if (Build.VERSION.SDK_INT >= 29) requestPermissions(arrayOf("android.permission.RECORD_AUDIO"), 3)
            startForegroundService(Intent(this, TargetService::class.java))
        }
        button("Lupakan perangkat tepercaya") {
            getSharedPreferences("trusted", MODE_PRIVATE).edit().clear().apply()
            toast("Semua perangkat tepercaya dilupakan. Koneksi berikutnya akan minta Izinkan lagi.")
        }
        button("Aktifkan kontrol (di HP target)") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        shareClip = button("Kirim salinan ke pengendali") { sendClip() }
        add(CheckBox(this).apply {
            text = "Hanya lihat (tanpa kontrol)"
            setOnCheckedChangeListener { _, on -> State.viewOnly = on }
            isChecked = State.viewOnly
        })
        chat = button("Kirim chat") { writeChat() }
        button("Riwayat sesi") {
            val file = java.io.File(filesDir, "riwayat.txt")
            android.app.AlertDialog.Builder(this).setTitle("Riwayat sesi")
                .setMessage(if (file.exists()) file.readLines().takeLast(30).joinToString("\n") else "Belum ada")
                .setPositiveButton("Tutup", null).show()
        }
        qr = add(ImageView(this))
        button("Pindai QR (pengendali)") {
            if (busy()) return@button
            safe {
                IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                    .setBeepEnabled(false).setPrompt("Pindai QR di HP target").initiateScan()
            }
        }
        button("Cari otomatis") { if (!busy()) safe { search() } }
        found = add(LinearLayout(this).apply { orientation = LinearLayout.VERTICAL })
        val ip = add(EditText(this).apply { hint = "atau ketik IP HP target" })
        button("Hubungkan") { connect(ip.text.toString().trim()) }
        stop = button("Putuskan") {
            if (State.targetOn) stopService(Intent(this, TargetService::class.java))
            else {
                cancelled = true
                val channel = State.channel
                if (channel != null) channel.close() else pending?.let { runCatching { it.close() } }
            }
        }
        screen = SurfaceView(this)
        screen.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { player.setSurface(h.surface) }
            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { player.setSurface(null) }
        })
        var lastSent = 0L
        screen.setOnTouchListener { v, e ->
            val phase = when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> 0
                MotionEvent.ACTION_MOVE -> 1
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> 2
                else -> -1
            }
            if (phase >= 0 && (phase != 1 || e.eventTime - lastSent >= 40)) {
                lastSent = e.eventTime
                sendControl(java.nio.ByteBuffer.allocate(10).put(12).put(phase.toByte())
                    .putFloat((e.x / v.width).coerceIn(0f, 1f))
                    .putFloat((e.y / v.height).coerceIn(0f, 1f)).array())
            }
            true
        }
        viewer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK); visibility = View.GONE; keepScreenOn = true
            addView(screen, FrameLayout.LayoutParams(-1, -1, 17))
            addView(Button(this@MainActivity).apply { text = "Putuskan"; setOnClickListener { State.channel?.close() } },
                FrameLayout.LayoutParams(-2, -2, 53))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { fit() } }
        }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(ScrollView(this@MainActivity).apply { addView(root) })
            val bar = LinearLayout(this@MainActivity)
            fun key(label: String, action: () -> Unit) = bar.addView(Button(this@MainActivity).apply {
                text = label; setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            key("Kembali") { sendControl(byteArrayOf(6, 1)) }
            key("Home") { sendControl(byteArrayOf(6, 2)) }
            key("Recent") { sendControl(byteArrayOf(6, 3)) }
            key("Ketik") { typeText() }
            key("Menu") { menu() }
            panel = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
                addView(viewer, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(bar)
            }
            addView(panel)
        })

        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) needed += "android.permission.POST_NOTIFICATIONS"
        if (Build.VERSION.SDK_INT >= 37) needed += "android.permission.ACCESS_LOCAL_NETWORK"
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    override fun onResume() { super.onResume(); State.onChange = { render() }; render() }

    private var autoAsked = false
    private fun maybeAutoAllow() {
        if (State.autoAsk && !autoAsked) {
            autoAsked = true
            safe { startActivityForResult(getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .createScreenCaptureIntent(), 2) }
        } else if (!State.autoAsk) autoAsked = false
    }
    override fun onPause() { State.onChange = null; super.onPause() }
    override fun onDestroy() {
        stopSearch()
        if (isFinishing && !State.targetOn) {
            cancelled = true
            State.channel?.close()
        }
        super.onDestroy()
    }

    private fun render() {
        maybeAutoAllow()
        val watching = !State.targetOn && State.channel != null
        viewer.visibility = if (watching) View.VISIBLE else View.GONE
        panel.visibility = viewer.visibility
        if (watching) fit()
        shareClip.visibility = if (State.targetOn && State.channel != null) View.VISIBLE else View.GONE
        chat.visibility = shareClip.visibility
        val ips = addresses()
        status.text = State.status + if (State.targetOn) "\nIP: ${ips.joinToString()}" else ""
        val ask = if (State.asking) View.VISIBLE else View.GONE
        allow.visibility = ask
        deny.visibility = ask
        stop.visibility = if (State.targetOn || State.channel != null || connecting) View.VISIBLE else View.GONE
        val show = State.targetOn && State.channel == null && ips.isNotEmpty()
        qr.visibility = if (show) View.VISIBLE else View.GONE
        if (show) qr.setImageBitmap(code("mirrorhp://${ips.first()}"))
    }

    private fun sendControl(data: ByteArray) {
        val channel = State.channel ?: return
        sender.execute { runCatching { channel.sendBytes(data) } }
    }

    private fun menu() {
        android.app.AlertDialog.Builder(this)
            .setItems(arrayOf("Kualitas video", "Kirim salinan ke HP target", "Screenshot", "Chat", "Volume +", "Volume -")) { _, i ->
                when (i) {
                    0 -> chooseQuality(); 1 -> sendClip(); 2 -> screenshot(); 3 -> writeChat()
                    else -> sendControl(byteArrayOf(6, i.toByte()))
                }
            }.show()
    }

    private fun sendClip() {
        val clip = getSystemService(android.content.ClipboardManager::class.java).primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this).toString() else ""
        if (text.isEmpty()) { toast("Belum ada teks yang disalin"); return }
        sendControl(byteArrayOf(10) + text.take(100_000).toByteArray())
        toast("Teks dikirim")
    }

    private fun receiveClip(text: String) = runOnUiThread {
        getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("MirrorHP", text))
        toast("Teks dari HP target disalin")
    }

    private fun writeChat() {
        val input = EditText(this)
        android.app.AlertDialog.Builder(this).setTitle("Chat")
            .setMessage(synchronized(State.chatLog) { State.chatLog.takeLast(10).joinToString("\n") }).setView(input)
            .setPositiveButton("Kirim") { _, _ ->
                val text = input.text.toString().take(1000)
                if (text.isNotBlank() && State.channel != null) {
                    State.chatLog.add("Saya: $text")
                    sendControl(byteArrayOf(11) + text.toByteArray())
                }
            }.setNegativeButton("Batal", null).show()
    }

    private fun screenshot() {
        if (screen.width == 0 || player.width == 0 || player.height == 0) { toast("Gambar belum muncul"); return }
        val image = Bitmap.createBitmap(player.width, player.height, Bitmap.Config.ARGB_8888)
        android.view.PixelCopy.request(screen, image, { result ->
            if (result != android.view.PixelCopy.SUCCESS) toast("Screenshot gagal") else safe { save(image) }
        }, android.os.Handler(mainLooper))
    }

    private fun save(image: Bitmap) {
        val name = "MirrorHP-${System.currentTimeMillis()}.png"
        val out = if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put("_display_name", name); put("mime_type", "image/png"); put("relative_path", "Pictures/MirrorHP")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(uri)!!
        } else java.io.File(getExternalFilesDir(null), name).outputStream()
        out.use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        toast(if (Build.VERSION.SDK_INT >= 29) "Tersimpan di Galeri" else "Tersimpan di folder aplikasi")
    }

    private fun chooseQuality() {
        android.app.AlertDialog.Builder(this).setTitle("Kualitas video")
            .setItems(arrayOf("Hemat", "Sedang", "Tinggi")) { _, i -> sendControl(byteArrayOf(9, i.toByte())) }
            .show()
    }

    private fun typeText() {
        val input = EditText(this)
        android.app.AlertDialog.Builder(this).setTitle("Ketik di HP target").setView(input)
            .setPositiveButton("Kirim") { _, _ -> sendControl(byteArrayOf(7) + input.text.toString().toByteArray()) }
            .setNeutralButton("Hapus 1 huruf") { _, _ -> sendControl(byteArrayOf(8)) }
            .setNegativeButton("Batal", null).show()
    }

    private fun fit() {
        val w = player.width; val h = player.height
        if (w == 0 || viewer.width == 0) return
        val scale = minOf(viewer.width.toFloat() / w, viewer.height.toFloat() / h)
        val nw = (w * scale).toInt(); val nh = (h * scale).toInt()
        val p = screen.layoutParams as FrameLayout.LayoutParams
        if (p.width != nw || p.height != nh) { p.width = nw; p.height = nh; screen.layoutParams = p }
    }

    private fun code(text: String): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 500, 500)
        return Bitmap.createBitmap(500, 500, Bitmap.Config.RGB_565).apply {
            for (x in 0 until 500) for (y in 0 until 500) setPixel(x, y, if (m.get(x, y)) Color.BLACK else Color.WHITE)
        }
    }

    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { n -> n.isUp && !n.isLoopback && listOf("rmnet", "ccmni", "tun").none { n.name.startsWith(it) } }
            .sortedBy { if (it.name.contains("wlan") || it.name.contains("ap")) 0 else 1 }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2) {
            State.consentCode = resultCode
            State.consent = data
            State.answer.offer(resultCode == RESULT_OK && data != null)
            return
        }
        val text = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)?.contents
        if (text != null && text.startsWith("mirrorhp://")) connect(text.removePrefix("mirrorhp://"))
        else super.onActivityResult(requestCode, resultCode, data)
    }

    private fun connect(host: String) {
        if (busy()) return
        if (host.isEmpty()) { toast("Isi IP HP target dulu"); return }
        connecting = true
        State.set("Menghubungkan ke $host ...")
        cancelled = false
        thread {
            var wasConnected = false
            var attempt = 0
            var retry: Boolean
            do {
                retry = false
                val socket = Socket()
                pending = socket
                try {
                    socket.connect(InetSocketAddress(host, State.PORT), 5000)
                    socket.soTimeout = 70000
                    val channel = Channel(socket, false)
                    State.set("Kode: ${channel.code}\nCocokkan dengan HP target, lalu tekan Izinkan di sana.")
                    if (channel.receive() == "OK") {
                        State.channel = channel
                        wasConnected = true
                        attempt = 0
                        State.set("Terhubung ke $host\nKode: ${channel.code}")
                        channel.keepAlive {
                            if (it[0].toInt() == 11) String(it, 1, it.size - 1).let { t ->
                                State.chatLog.add("Target: $t"); runOnUiThread { toast("Chat: $t") }
                            }
                            else if (it[0].toInt() == 10) receiveClip(String(it, 1, it.size - 1))
                            else player.onPacket(it)
                        }
                        State.set("Sesi diakhiri")
                    } else State.set("Ditolak oleh HP target")
                } catch (e: Exception) {
                    retry = wasConnected && !cancelled && !socket.isClosed && ++attempt <= 5
                    State.set(when {
                        retry -> "Koneksi putus, menyambung ulang ($attempt/5)...\nTekan Izinkan lagi di HP target."
                        cancelled || socket.isClosed -> "Sesi diakhiri"
                        else -> "Koneksi terputus atau gagal"
                    })
                } finally {
                    player.reset()
                    State.channel = null
                    runCatching { socket.close() }
                    State.refresh()
                }
                if (retry) Thread.sleep(3000)
            } while (retry && !cancelled)
            connecting = false
            State.refresh()
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun busy(): Boolean {
        val reason = when {
            State.targetOn -> "HP ini masih mode target. Tekan Putuskan dulu."
            connecting || State.channel != null -> "Masih ada koneksi yang berjalan"
            else -> return false
        }
        toast(reason)
        return true
    }

    private fun safe(action: () -> Unit) {
        try { action() } catch (e: Exception) { showError(e.stackTraceToString()) }
    }

    private fun showError(text: String) {
        val short = text.take(3000)
        android.app.AlertDialog.Builder(this).setTitle("Terjadi error").setMessage(short)
            .setPositiveButton("Salin") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("error", short))
            }
            .setNegativeButton("Tutup", null).show()
    }

    private fun search() {
        stopSearch()
        found.removeAllViews()
        val manager = getSystemService(NsdManager::class.java)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                manager.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                    override fun onServiceResolved(i: NsdServiceInfo) {
                        val host = i.host?.hostAddress ?: return
                        runOnUiThread {
                            found.addView(Button(this@MainActivity).apply {
                                text = "${i.serviceName} ($host)"
                                setOnClickListener { connect(host) }
                            })
                        }
                    }
                })
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, e: Int) {}
            override fun onStopDiscoveryFailed(type: String, e: Int) {}
        }
        discovery = listener
        manager.discoverServices(State.TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun stopSearch() {
        discovery?.let { runCatching { getSystemService(NsdManager::class.java).stopServiceDiscovery(it) } }
        discovery = null
    }
}

class CrashLogger(private val file: java.io.File, private val next: Thread.UncaughtExceptionHandler?) :
    Thread.UncaughtExceptionHandler {
    override fun uncaughtException(t: Thread, e: Throwable) {
        runCatching { file.writeText(e.stackTraceToString()) }
        next?.uncaughtException(t, e)
    }
}
