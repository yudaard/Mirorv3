package com.mirrorhp

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.*
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.WindowManager
import java.nio.ByteBuffer
import kotlin.concurrent.thread

private const val VIDEO: Byte = 1
private const val AUDIO: Byte = 2
private const val SIZE: Byte = 3
private const val CONFIG: Byte = 4
private const val RATE = 22050

/** Sisi target: merekam layar (H.264) dan suara media (PCM). */
class Capture(private val context: Context, private val projection: MediaProjection, private val channel: Channel) {
    @Volatile private var running = true
    private val threads = mutableListOf<Thread>()
    @Volatile private var newBitrate = 0

    fun setQuality(level: Int) {
        newBitrate = when (level) { 0 -> 1_000_000; 2 -> 5_000_000; else -> 2_500_000 }
    }

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() { if (running) channel.close() }
    }

    @Suppress("DEPRECATION")
    fun start() {
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        val m = android.util.DisplayMetrics()
        context.getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(m)
        val scale = minOf(1f, 960f / maxOf(m.widthPixels, m.heightPixels))
        val w = (m.widthPixels * scale).toInt() / 16 * 16
        val h = (m.heightPixels * scale).toInt() / 16 * 16
        State.frameW = w; State.frameH = h
        channel.sendBytes(ByteBuffer.allocate(9).put(SIZE).putInt(w).putInt(h).array())

        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_500_000)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val codec = MediaCodec.createEncoderByType("video/avc")
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        val display = projection.createVirtualDisplay("MirrorHP", w, h, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)

        threads += thread {
            val info = MediaCodec.BufferInfo()
            var lastSync = 0L
            var skipping = false
            var maxRate = 2_500_000
            var curRate = maxRate
            var lastAdjust = System.currentTimeMillis()
            fun applyRate() = codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, curRate) })
            try {
                while (running) {
                    if (System.currentTimeMillis() - lastSync > 2000) {
                        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                        lastSync = System.currentTimeMillis()
                    }
                    val rate = newBitrate
                    if (rate != 0) {
                        newBitrate = 0
                        maxRate = rate; curRate = rate; applyRate()
                    }
                    val i = codec.dequeueOutputBuffer(info, 100_000)
                    if (i < 0) continue
                    val buffer = codec.getOutputBuffer(i)!!
                    val data = ByteArray(info.size + 1)
                    data[0] = if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) CONFIG else VIDEO
                    buffer.position(info.offset)
                    buffer.get(data, 1, info.size)
                    codec.releaseOutputBuffer(i, false)
                    // Jaringan tertinggal: buang bingkai sampai bingkai kunci berikutnya
                    if (data[0] == VIDEO) {
                        val backlog = channel.videoBacklog()
                        if (backlog > 5 && !skipping) {
                            skipping = true
                            curRate = maxOf(600_000, curRate * 7 / 10); applyRate()
                            lastAdjust = System.currentTimeMillis()
                        } else if (curRate < maxRate && System.currentTimeMillis() - lastAdjust > 5000) {
                            // Jaringan sudah lancar: naikkan kualitas pelan-pelan
                            curRate = minOf(maxRate, curRate * 12 / 10); applyRate()
                            lastAdjust = System.currentTimeMillis()
                        }
                        if (skipping) {
                            if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME == 0 || backlog > 1) continue
                            skipping = false
                        }
                    }
                    channel.sendBytes(data)
                }
            } catch (e: Exception) {
                if (running) channel.close()
            } finally {
                runCatching { display?.release() }
                runCatching { codec.stop() }
                codec.release()
                surface.release()
            }
        }
        if (Build.VERSION.SDK_INT >= 29 && context.checkSelfPermission("android.permission.RECORD_AUDIO")
            == PackageManager.PERMISSION_GRANTED) startAudio()
    }

    @Suppress("MissingPermission", "NewApi")
    private fun startAudio() {
        val record = runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            AudioRecord.Builder().setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .build().apply { startRecording() }
        }.getOrNull() ?: return
        threads += thread {
            val data = ByteArray(4097).also { it[0] = AUDIO }
            try {
                while (running) {
                    val n = record.read(data, 1, 4096)
                    if (n <= 0) break
                    channel.sendBytes(data.copyOf(n + 1))
                }
            } catch (e: Exception) {
                if (running) channel.close()
            } finally {
                runCatching { record.stop() }
                record.release()
            }
        }
    }

    fun stop() {
        running = false
        threads.forEach { it.join(1000) }
        runCatching { projection.unregisterCallback(callback) }
        runCatching { projection.stop() }
    }
}

/** Sisi pengendali: menampilkan video dan memutar suara. */
class Player {
    @Volatile var width = 0
    @Volatile var height = 0
    private var surface: Surface? = null
    private var config: ByteArray? = null
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null

    // Decoding dikerjakan di thread sendiri, terpisah dari thread pembaca jaringan.
    // Kalau decoder sempat tertinggal, bingkai lama dibuang (bukan ditumpuk), supaya
    // delay tidak terus membesar seiring waktu dan gambar selalu mengejar yang terbaru.
    private val queue = java.util.concurrent.LinkedBlockingDeque<ByteArray>(15)
    @Volatile private var needKey = true
    @Volatile private var decoding = true
    private val decodeThread = thread(name = "mirrorhp-decode") {
        while (decoding) {
            val d = queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            synchronized(this) { runCatching { decode(d) }.onFailure { release() } }
        }
    }

    @Synchronized fun setSurface(s: Surface?) { release(); surface = s }

    @Synchronized fun reset() {
        release(); width = 0; height = 0; config = null
        track?.release(); track = null
        queue.clear()
    }

    fun onPacket(d: ByteArray) {
        when (d[0]) {
            SIZE -> ByteBuffer.wrap(d, 1, 8).let { width = it.int; height = it.int; State.refresh() }
            CONFIG -> synchronized(this) { config = d.copyOfRange(1, d.size); release(); queue.clear() }
            // Membuang bingkai sembarangan membuat gambar pecah: buang semua, tunggu bingkai kunci
            VIDEO -> if (!queue.offer(d)) { queue.clear(); needKey = true }
            AUDIO -> play(d)
        }
    }

    fun destroy() { decoding = false }

    private fun isKey(d: ByteArray): Boolean {
        for (i in 1 until minOf(d.size - 3, 128)) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val type = d[i + 3].toInt() and 0x1f
                if (type == 5 || type == 7) return true
            }
        }
        return false
    }

    private fun decode(d: ByteArray) {
        val c = codec ?: create() ?: return
        if (needKey) { if (!isKey(d)) return; needKey = false }
        val info = MediaCodec.BufferInfo()
        fun drain(wait: Long) {
            var o = c.dequeueOutputBuffer(info, wait)
            while (o >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (o >= 0) c.releaseOutputBuffer(o, true)
                o = c.dequeueOutputBuffer(info, 0)
            }
        }
        var i = c.dequeueInputBuffer(20_000)
        var tries = 0
        while (i < 0 && tries++ < 10) { drain(0); i = c.dequeueInputBuffer(20_000) }
        if (i < 0) { needKey = true; return }
        c.getInputBuffer(i)!!.put(d, 1, d.size - 1)
        c.queueInputBuffer(i, 0, d.size - 1, System.nanoTime() / 1000, 0)
        drain(10_000)
    }

    private fun create(): MediaCodec? {
        val s = surface ?: return null
        val header = config ?: return null
        val c = MediaCodec.createDecoderByType("video/avc")
        c.configure(MediaFormat.createVideoFormat("video/avc", width, height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(header))
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }, s, null, 0)
        c.start()
        codec = c
        needKey = true
        return c
    }

    private fun play(d: ByteArray) {
        val t = track ?: AudioTrack.Builder()
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(8192, AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT))).build().also { it.play(); track = it }
        t.write(d, 1, d.size - 1, AudioTrack.WRITE_NON_BLOCKING)
    }

    private fun release() {
        runCatching { codec?.release() }
        codec = null
    }
}
