package com.mirrorhp

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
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
import com.mirrorhp.UI.dangerButton
import com.mirrorhp.UI.dp
import com.mirrorhp.UI.ghostButton
import com.mirrorhp.UI.primaryButton
import com.mirrorhp.UI.rounded
import com.mirrorhp.UI.sectionCard
import com.mirrorhp.UI.setDot
import com.mirrorhp.UI.spacer
import com.mirrorhp.UI.statusPill
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var statusDot: View
    private lateinit var shareClip: Button
    private lateinit var chat: Button
    private lateinit var screen: SurfaceView
    private lateinit var viewer: FrameLayout
    private val player = State.player
    private lateinit var bubble: Button
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor()
    private lateinit var qr: ImageView
    private lateinit var allow: Button
    private lateinit var deny: Button
    private lateinit var stop: Button
    private lateinit var found: LinearLayout
    private lateinit var askCard: LinearLayout
    private lateinit var statusWord: TextView

    private fun full() = LinearLayout.LayoutParams(-1, -2)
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

        val bg = resources.getColor(R.color.bg, theme)
        val textSecondary = resources.getColor(R.color.text_secondary, theme)
        val textPrimary = resources.getColor(R.color.text_primary, theme)
        val strokeColor = resources.getColor(R.color.stroke, theme)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(18), dp(28), dp(18), dp(28))
        }

        root.addView(TextView(this).apply {
            text = "Mirror HP"
            setTextColor(textPrimary)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Mirroring dan kontrol HP ke HP lewat WiFi/hotspot"
            setTextColor(textSecondary)
            textSize = 13f
            setPadding(0, dp(4), 0, dp(20))
        })

        val (pillRow, dot, label) = statusPill()
        statusDot = dot; statusWord = label
        root.addView(pillRow, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) })
        status = TextView(this).apply {
            setTextColor(textSecondary); textSize = 13f
            setPadding(0, 0, 0, dp(20))
        }
        root.addView(status)

        // Kartu permintaan koneksi: hanya tampak saat ada perangkat yang minta diizinkan.
        askCard = sectionCard("Permintaan koneksi")
        val askRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        allow = primaryButton("Izinkan") {
            State.asking = false; render()
            safe { startActivityForResult(getSystemService(android.media.projection.MediaProjectionManager::class.java)
                .createScreenCaptureIntent(), 2) }
        }
        deny = dangerButton("Tolak") { State.asking = false; State.answer.offer(false); render() }
        askRow.addView(allow, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        askRow.addView(deny, LinearLayout.LayoutParams(0, -2, 1f))
        askCard.addView(askRow)
        root.addView(askCard)

        // Kartu "jadi target": HP ini dikendalikan dari HP lain.
        val targetCard = sectionCard("Jadikan HP ini target")
        targetCard.addView(primaryButton("Jadikan HP ini target") {
            if (Build.VERSION.SDK_INT >= 29) requestPermissions(arrayOf("android.permission.RECORD_AUDIO"), 3)
            startForegroundService(Intent(this, TargetService::class.java))
        }, full())
        targetCard.addView(spacer(this, 10))
        targetCard.addView(ghostButton("Aktifkan kontrol (di HP target)") {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, full())
        targetCard.addView(spacer(this, 10))
        targetCard.addView(ghostButton("Lupakan perangkat tepercaya") {
            getSharedPreferences("trusted", MODE_PRIVATE).edit().clear().apply()
            toast("Semua perangkat tepercaya dilupakan. Koneksi berikutnya akan minta Izinkan lagi.")
        }, full())
        targetCard.addView(spacer(this, 14))
        targetCard.addView(CheckBox(this).apply {
            text = "Hanya lihat (tanpa kontrol)"
            setTextColor(textPrimary)
            setOnCheckedChangeListener { _, on -> State.viewOnly = on }
            isChecked = State.viewOnly
        })
        targetCard.addView(spacer(this, 10))
        shareClip = ghostButton("Kirim salinan ke pengendali") { sendClip() }
        targetCard.addView(shareClip, full())
        targetCard.addView(spacer(this, 10))
        chat = ghostButton("Kirim chat") { writeChat() }
        targetCard.addView(chat, full())
        targetCard.addView(spacer(this, 10))
        targetCard.addView(ghostButton("Riwayat sesi") {
            val file = java.io.File(filesDir, "riwayat.txt")
            android.app.AlertDialog.Builder(this).setTitle("Riwayat sesi")
                .setMessage(if (file.exists()) file.readLines().takeLast(30).joinToString("\n") else "Belum ada")
                .setPositiveButton("Tutup", null).show()
        }, full())
        qr = ImageView(this)
        targetCard.addView(qr, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        root.addView(targetCard)

        // Kartu "jadi pengendali": menyambung ke HP target.
        val controllerCard = sectionCard("Jadikan HP ini pengendali")
        controllerCard.addView(primaryButton("Pindai QR di HP target") {
            if (busy()) return@primaryButton
            safe {
                IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                    .setBeepEnabled(false).setPrompt("Pindai QR di HP target").initiateScan()
            }
        }, full())
        controllerCard.addView(spacer(this, 10))
        controllerCard.addView(ghostButton("Cari otomatis di WiFi") { if (!busy()) safe { search() } }, full())
        found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        controllerCard.addView(found, full())
        controllerCard.addView(spacer(this, 10))
        val ip = EditText(this).apply {
            hint = "atau ketik IP HP target"
            setHintTextColor(textSecondary); setTextColor(textPrimary)
            background = rounded(Color.TRANSPARENT, 14, this@MainActivity, strokeColor, 1)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        controllerCard.addView(ip, full())
        controllerCard.addView(spacer(this, 10))
        controllerCard.addView(primaryButton("Hubungkan") { connect(ip.text.toString().trim()) }, full())
        root.addView(controllerCard)

        stop = dangerButton("Putuskan") {
            if (State.targetOn) stopService(Intent(this, TargetService::class.java))
            else {
                cancelled = true
                val channel = State.channel
                if (channel != null) channel.close() else pending?.let { runCatching { it.close() } }
            }
        }
        root.addView(stop, full())
        screen = org.webrtc.SurfaceViewRenderer(this).also {
            it.init(Rtc.egl.eglBaseContext, null)
            it.setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            Rtc.view = it
        }
        // Ketuk dikirim sebagai satu perintah utuh, jadi jeda jaringan tidak mengubahnya jadi tekan lama.
        var lastSent = 0L
        var startX = 0f; var startY = 0f; var curX = 0f; var curY = 0f
        var holding = false
        var holdSince = 0L
        var pendingUp: Runnable? = null
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        fun sendTouch(phase: Int, x: Float, y: Float) {
            sendControl(java.nio.ByteBuffer.allocate(10).put(12).put(phase.toByte())
                .putFloat((x / screen.width).coerceIn(0f, 1f))
                .putFloat((y / screen.height).coerceIn(0f, 1f)).array())
        }
        val startHold = Runnable {
            holding = true; holdSince = android.os.SystemClock.uptimeMillis()
            sendTouch(0, startX, startY)
        }
        screen.setOnTouchListener { v, e ->
            curX = e.x; curY = e.y
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pendingUp?.let { v.removeCallbacks(it); it.run() }
                    startX = e.x; startY = e.y; holding = false
                    v.postDelayed(startHold, 400L)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!holding && kotlin.math.hypot(e.x - startX, e.y - startY) > slop) {
                        v.removeCallbacks(startHold)
                        holding = true; holdSince = 0L
                        sendTouch(0, startX, startY)
                    }
                    if (holding && e.eventTime - lastSent >= 40) {
                        lastSent = e.eventTime
                        sendTouch(1, e.x, e.y)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(startHold)
                    if (holding) {
                        val x = curX; val y = curY
                        val up = Runnable { pendingUp = null; sendTouch(2, x, y) }
                        // Tekan lama ditahan minimal 700 ms agar terbaca di HP target
                        val wait = holdSince + 700 - android.os.SystemClock.uptimeMillis()
                        if (holdSince > 0 && wait > 0) { pendingUp = up; v.postDelayed(up, wait) } else up.run()
                        holding = false
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) sendTouch(3, startX, startY)
                }
            }
            true
        }
        viewer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK); visibility = View.GONE; keepScreenOn = true
            addView(screen, FrameLayout.LayoutParams(-1, -1, 17))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { fit() } }
        }
        // Balon melayang berisi semua menu (Kembali, Home, Recent, Ketik, dll), bisa digeser
        // ke posisi mana saja supaya tidak menutupi bagian layar yang sedang dikontrol.
        bubble = Button(this).apply {
            text = "☰"; textSize = 20f; setTextColor(Color.parseColor("#0B1120"))
            typeface = Typeface.DEFAULT_BOLD
            background = rounded(resources.getColor(R.color.accent, theme), 999, this@MainActivity)
        }
        var bStartX = 0f; var bStartY = 0f; var bRawX = 0f; var bRawY = 0f; var bMoved = false
        var bHidden = false
        bubble.setOnTouchListener { v, e ->
            val area = v.parent as View
            val minX = area.paddingLeft.toFloat()
            val maxX = (area.width - area.paddingRight - v.width).toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    bStartX = v.x; bStartY = v.y
                    bRawX = e.rawX; bRawY = e.rawY; bMoved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - bRawX; val dy = e.rawY - bRawY
                    if (kotlin.math.abs(dx) > 12 || kotlin.math.abs(dy) > 12) bMoved = true
                    if (bMoved) {
                        v.x = bStartX + dx
                        v.y = (bStartY + dy).coerceIn(area.paddingTop.toFloat(),
                            maxOf(area.paddingTop, area.height - area.paddingBottom - v.height).toFloat())
                        v.alpha = 1f
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val left = v.x + v.width / 2 < area.width / 2
                    if (bHidden) {
                        // Ketuk atau geser ke tengah: munculkan lagi
                        bHidden = false; v.alpha = 1f
                        v.x = if (bMoved) v.x.coerceIn(minX + 32, maxOf(minX + 32, maxX - 32))
                              else if (left) minX + 32 else maxX - 32
                    } else if (bMoved && (v.x <= minX + 8 || v.x >= maxX - 8)) {
                        // Digeser sampai tepi: sembunyikan, sisakan sedikit untuk ditarik
                        bHidden = true; v.alpha = 0.5f
                        v.x = if (left) minX - v.width * 0.65f else maxX + v.width * 0.65f
                    } else if (!bMoved && e.actionMasked == MotionEvent.ACTION_UP) menu()
                }
            }
            true
        }
        // Agar geser dari tepi tidak dianggap gestur Kembali oleh Android
        if (Build.VERSION.SDK_INT >= 29) bubble.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, v.width, v.height))
        }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            // Layar diputar: kembalikan gelembung ke posisi awal agar tidak hilang
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
                if (r - l != orr - ol || b - t != ob - ot) {
                    bubble.translationX = 0f; bubble.translationY = 0f; bubble.alpha = 1f; bHidden = false
                }
            }
            addView(ScrollView(this@MainActivity).apply { addView(root) })
            addView(viewer)
            addView(bubble, FrameLayout.LayoutParams(130, 130).apply {
                gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
                marginEnd = 32; bottomMargin = 180
            })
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
        val renderer = screen as org.webrtc.SurfaceViewRenderer
        if (Rtc.view === renderer) Rtc.view = null
        renderer.release()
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
        bubble.visibility = viewer.visibility
        if (watching) fit() else (screen as org.webrtc.SurfaceViewRenderer).clearImage()
        shareClip.visibility = if (State.targetOn && State.channel != null) View.VISIBLE else View.GONE
        chat.visibility = shareClip.visibility
        val ips = addresses()
        status.text = State.status + if (State.targetOn) "\nIP: ${ips.joinToString()}" else ""
        statusWord.text = when {
            watching || (State.targetOn && State.channel != null) -> "Tersambung"
            State.asking -> "Menunggu izin"
            connecting -> "Menghubungkan..."
            State.targetOn -> "Menunggu koneksi"
            else -> "Siap"
        }
        setDot(statusDot, this, when {
            watching || (State.targetOn && State.channel != null) -> R.color.ok_dot
            State.asking || connecting -> R.color.warn
            else -> R.color.idle_dot
        })
        val ask = if (State.asking) View.VISIBLE else View.GONE
        askCard.visibility = ask
        stop.visibility = if (State.targetOn || State.channel != null || connecting) View.VISIBLE else View.GONE
        val show = State.targetOn && State.channel == null && ips.isNotEmpty()
        qr.visibility = if (show) View.VISIBLE else View.GONE
        if (show) qr.setImageBitmap(code("mirrorhp://${ips.first()}"))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!State.targetOn && State.channel != null) sendControl(byteArrayOf(6, 1))
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun sendControl(data: ByteArray) {
        val channel = State.channel ?: return
        sender.execute { runCatching { channel.sendBytes(data, urgent = true) } }
    }

    private fun menu() {
        android.app.AlertDialog.Builder(this)
            .setItems(arrayOf(
                "Kembali", "Home", "Recent", "Ketik",
                "Kualitas video", "Kirim salinan ke HP target", "Screenshot", "Chat",
                "Volume +", "Volume -", "Putuskan"
            )) { _, i ->
                when (i) {
                    0 -> sendControl(byteArrayOf(6, 1))
                    1 -> sendControl(byteArrayOf(6, 2))
                    2 -> sendControl(byteArrayOf(6, 3))
                    3 -> typeText()
                    4 -> chooseQuality()
                    5 -> sendClip()
                    6 -> screenshot()
                    7 -> writeChat()
                    8 -> sendControl(byteArrayOf(6, 4))
                    9 -> sendControl(byteArrayOf(6, 5))
                    else -> State.channel?.close()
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
                            else if (it[0].toInt() == 20) Rtc.onSdp(applicationContext, channel, it)
                            else player.onPacket(it)
                        }
                        Rtc.close()
                        State.set("Sesi diakhiri")
                    } else State.set("Ditolak oleh HP target")
                } catch (e: Exception) {
                    Rtc.close()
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
                            val item = with(this@MainActivity) { ghostButton("${i.serviceName} ($host)") { connect(host) } }
                            found.addView(item, full().apply { topMargin = this@MainActivity.dp(8) })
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
