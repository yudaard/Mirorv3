package com.mirrorhp

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class TargetService : Service() {
    private var server: ServerSocket? = null
    private var client: Socket? = null
    private var capture: Capture? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var nsd: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        if (server != null) return START_NOT_STICKY
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("sesi", "Sesi", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("minta", "Permintaan", NotificationManager.IMPORTANCE_HIGH))
        val note = notification("sesi", "Menunggu koneksi")
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(1, note)
        try {
            server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(State.PORT)) }
        } catch (e: Exception) {
            State.set("Gagal membuka port: ${e.message}"); stopSelf(); return START_NOT_STICKY
        }
        State.targetOn = true
        State.set("Menunggu koneksi")
        register()
        thread {
            while (server?.isClosed == false) {
                val socket = runCatching { server!!.accept() }.getOrNull() ?: break
                serve(socket)
            }
        }
        return START_NOT_STICKY
    }

    private fun log(text: String) = runCatching {
        val time = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())
        java.io.File(filesDir, "riwayat.txt").appendText("$time  $text\n")
    }

    private fun serve(socket: Socket) {
        client = socket
        var channel: Channel? = null
        try {
            socket.soTimeout = 10000
channel = Channel(socket, true)
            val prefs = getSharedPreferences("trusted", MODE_PRIVATE)
            val trusted = prefs.getBoolean(channel.peerFingerprint, false)
            val ok: Boolean
            if (trusted) {
                State.set("Perangkat tepercaya, menyambung otomatis")
                State.answer.clear()
                State.autoAsk = true
                ok = State.answer.poll(60, TimeUnit.SECONDS) == true
                State.autoAsk = false
            } else {
                State.answer.clear()
                State.asking = true
                State.set("Permintaan koneksi\nKode: ${channel.code}\nPerangkat itu akan bisa MELIHAT dan MENGONTROL HP ini.\nIzinkan hanya jika kodenya sama.")
                notify(2, notification("minta", "Permintaan koneksi, kode ${channel.code}"))
                ok = State.answer.poll(60, TimeUnit.SECONDS) == true
                State.asking = false
                getSystemService(NotificationManager::class.java).cancel(2)
                if (ok) prefs.edit().putBoolean(channel.peerFingerprint, true).apply()
            }
            channel.send(if (ok) "OK" else "NO")
            if (ok) {
                State.channel = channel
                State.set("Terhubung dengan HP pengendali")
                notify(1, notification("sesi", "Sesi aktif: HP ini sedang terhubung"))
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification("sesi", "Layar HP ini sedang dibagikan"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                val projection = getSystemService(android.media.projection.MediaProjectionManager::class.java)
                    .getMediaProjection(State.consentCode, State.consent!!)!!
                capture = Capture(this, projection, channel).also { it.start() }
                log("Sesi dimulai")
                channel.keepAlive {
                    if (it[0].toInt() == 9 && it.size == 2) capture?.setQuality(it[1].toInt())
                    else if (it[0].toInt() == 11) {
                        val text = String(it, 1, it.size - 1)
                        State.chatLog.add("Pengendali: $text")
                        main.post { android.widget.Toast.makeText(this, "Chat: $text", 1).show() }
                    }
                    else if (State.viewOnly) { /* kontrol dan salinan diabaikan */ }
                    else if (it.isNotEmpty() && it[0].toInt() == 10) {
                        val text = String(it, 1, it.size - 1)
                        main.post {
                            getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(android.content.ClipData.newPlainText("MirrorHP", text))
                            android.widget.Toast.makeText(this, "Teks dari pengendali disalin", 0).show()
                        }
                    } else ControlService.handle(it)
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("MirrorHP", "sesi", e)
            main.post { android.widget.Toast.makeText(this, "Sesi berhenti: ${e.message}", 1).show() }
        } finally {
            if (capture != null) log("Sesi selesai")
            ControlService.release()
            capture?.stop(); capture = null
            State.consent = null
            if (Build.VERSION.SDK_INT >= 29 && server?.isClosed == false)
                runCatching { startForeground(1, notification("sesi", "Menunggu koneksi"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            State.asking = false
            State.channel = null
            runCatching { socket.close() }
            if (server?.isClosed == false) {
                State.set("Menunggu koneksi")
                getSystemService(NotificationManager::class.java).cancel(2)
                notify(1, notification("sesi", "Menunggu koneksi"))
            }
        }
    }

    private fun notify(id: Int, n: Notification) =
        getSystemService(NotificationManager::class.java).notify(id, n)

    private fun notification(channelId: String, text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, TargetService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Mirror HP").setContentText(text)
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Putuskan", stop).build())
            .build()
    }

    private fun register() {
        val info = NsdServiceInfo().apply {
            serviceName = "MirrorHP-${Build.MODEL}"; serviceType = State.TYPE; port = State.PORT
        }
        nsd = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, nsd)
    }

    override fun onDestroy() {
        State.answer.offer(false)
        State.channel?.close()
        runCatching { server?.close() }
        if (State.channel == null) runCatching { client?.close() }
        nsd?.let { runCatching { getSystemService(NsdManager::class.java).unregisterService(it) } }
        getSystemService(NotificationManager::class.java).cancel(2)
        State.targetOn = false
        State.set("Mode target dimatikan")
    }
}
