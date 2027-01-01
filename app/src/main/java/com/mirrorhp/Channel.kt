package com.mirrorhp

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** ECDH + AES-GCM. Pengendali mengirim komitmen kuncinya dulu agar kode verifikasi tidak bisa dipalsukan. */
class Channel(private val socket: Socket, isTarget: Boolean) {
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())
    private val sendKey: SecretKeySpec
    private val recvKey: SecretKeySpec
    private var sendCount = 0L
    private var recvCount = 0L
    val code: String
    val peerFingerprint: String

    // Antrean kirim dengan prioritas: perintah (sentuh, tombol, chat) dikirim duluan,
    // sebelum data video/suara yang jauh lebih besar. Ini mencegah tap/sentuh jadi
    // terasa seperti tekan lama akibat tertahan di belakang kiriman video.
    private data class Out(val urgent: Boolean, val seq: Long, val data: ByteArray)
    private val seqGen = AtomicLong()
    private val outQueue = PriorityBlockingQueue<Out>(64) { a, b ->
        if (a.urgent != b.urgent) (if (a.urgent) -1 else 1) else a.seq.compareTo(b.seq)
    }
    @Volatile private var writing = true

    init {
        socket.tcpNoDelay = true
        socket.sendBufferSize = 128 * 1024
        val pair = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val mine = pair.public.encoded
        val peer: ByteArray
        if (isTarget) {
            val commit = read()
            write(mine)
            peer = read()
            require(MessageDigest.isEqual(commit, sha(peer))) { "Komitmen tidak cocok" }
        } else {
            write(sha(mine))
            peer = read()
            write(mine)
        }
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peer)), true)
            generateSecret()
        }
        val c = if (isTarget) peer else mine
        val t = if (isTarget) mine else peer
        fun derive(label: String) = sha(label.toByteArray(), secret, c, t)
        val n = ByteBuffer.wrap(derive("sas")).int.toLong() and 0xffffffffL
        code = (n % 1_000_000).toString().padStart(6, '0')
        val toTarget = SecretKeySpec(derive("c2t"), "AES")
        val toController = SecretKeySpec(derive("t2c"), "AES")
        sendKey = if (isTarget) toController else toTarget
        recvKey = if (isTarget) toTarget else toController
        peerFingerprint = sha(peer).joinToString("") { "%02x".format(it) }
        kotlin.concurrent.thread {
            try {
                while (writing) {
                    val item = outQueue.take()
                    write(cipher(Cipher.ENCRYPT_MODE, sendKey, sendCount++).doFinal(item.data))
                }
            } catch (e: Exception) { /* soket ditutup, sesi berakhir */ }
        }
    }

    private fun sha(vararg parts: ByteArray) =
        MessageDigest.getInstance("SHA-256").apply { parts.forEach { update(it) } }.digest()

    private fun write(data: ByteArray) {
        output.writeInt(data.size); output.write(data); output.flush()
    }

    private fun read(): ByteArray {
        val size = input.readInt()
        require(size in 1..4_000_000) { "Ukuran paket tidak valid" }
        return ByteArray(size).also { input.readFully(it) }
    }

    private fun cipher(mode: Int, key: SecretKeySpec, count: Long) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(count).array()))
        }

    /** urgent = true untuk perintah (sentuh, tombol, chat, teks): dikirim lebih dulu daripada video/suara. */
    fun sendBytes(data: ByteArray, urgent: Boolean = false) {
        outQueue.put(Out(urgent, seqGen.getAndIncrement(), data))
    }

    /** Jumlah bingkai video yang masih antre dikirim. */
    fun videoBacklog() = outQueue.count { !it.urgent && it.data[0] == 1.toByte() }

    fun send(text: String) = sendBytes(text.toByteArray(), urgent = true)

    private fun receiveBytes() = cipher(Cipher.DECRYPT_MODE, recvKey, recvCount++).doFinal(read())

    fun receive() = String(receiveBytes())

    /** Menjaga sesi tetap hidup sampai salah satu pihak memutus. */
    fun keepAlive(onData: (ByteArray) -> Unit = {}) {
        socket.soTimeout = 15000
        kotlin.concurrent.thread {
            runCatching { while (!socket.isClosed) { send("PING"); Thread.sleep(5000) } }
        }
        while (true) {
            val d = receiveBytes()
            if (d.isNotEmpty() && d[0] < 32) onData(d) else if (String(d) == "BYE") break
        }
    }

    fun close() = kotlin.concurrent.thread {
        runCatching { send("BYE") }
        val start = System.currentTimeMillis()
        while (outQueue.isNotEmpty() && System.currentTimeMillis() - start < 500) Thread.sleep(10)
        writing = false
        runCatching { socket.close() }
    }
}
