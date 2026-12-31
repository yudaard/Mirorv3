package com.mirrorhp

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.*
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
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

    init {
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

    @Synchronized
    fun sendBytes(data: ByteArray) =
        write(cipher(Cipher.ENCRYPT_MODE, sendKey, sendCount++).doFinal(data))

    fun send(text: String) = sendBytes(text.toByteArray())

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
        runCatching { socket.close() }
    }
}
