package com.mirrorhp

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import org.webrtc.*

/** Video lewat WebRTC di jaringan lokal. Perkenalan (SDP) lewat Channel yang sudah terenkripsi. */
object Rtc {
    private const val OFFER = 20
    private const val ANSWER = 21
    val egl: EglBase by lazy { EglBase.create() }
    @Volatile var view: VideoSink? = null

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var sender: RtpSender? = null

    private fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
            .builder(context.applicationContext).createInitializationOptions())
        return PeerConnectionFactory.builder()
            // Tanpa monitor jaringan, antarmuka hotspot juga ikut terbaca
            .setOptions(PeerConnectionFactory.Options().apply { disableNetworkMonitor = true })
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory().also { factory = it }
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String) { State.set("WebRTC gagal: $e") }
        override fun onSetFailure(e: String) { State.set("WebRTC gagal: $e") }
    }

    private fun connection(context: Context, channel: Channel, type: Int): PeerConnection {
        val config = PeerConnection.RTCConfiguration(emptyList())
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        return factory(context).createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s != PeerConnection.IceGatheringState.COMPLETE) return
                val sdp = pc?.localDescription?.description ?: return
                channel.sendBytes(byteArrayOf(type.toByte()) + sdp.toByteArray(), urgent = true)
            }
            override fun onTrack(t: RtpTransceiver) {
                (t.receiver.track() as? VideoTrack)?.addSink { frame -> view?.onFrame(frame) }
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                if (s == PeerConnection.IceConnectionState.FAILED) State.set("Video gagal tersambung")
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceCandidate(c: IceCandidate) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(d: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        })!!.also { pc = it }
    }

    /** Sisi target: rekam layar lalu tawarkan koneksi. Mengembalikan proyeksi untuk rekam suara. */
    @Synchronized fun share(context: Context, channel: Channel, consent: Intent,
                            w: Int, h: Int, onStop: () -> Unit): MediaProjection {
        close()
        val peer = connection(context, channel, OFFER)
        val screen = ScreenCapturerAndroid(consent, object : MediaProjection.Callback() {
            override fun onStop() { onStop() }
        })
        capturer = screen
        val textures = SurfaceTextureHelper.create("layar", egl.eglBaseContext).also { helper = it }
        val video = factory(context).createVideoSource(true).also { source = it }
        screen.initialize(textures, context.applicationContext, video.capturerObserver)
        screen.startCapture(w, h, 30)
        val t = factory(context).createVideoTrack("layar", video).also { track = it }
        sender = peer.addTrack(t)
        setQuality(1)
        peer.createOffer(object : Sdp() {
            override fun onCreateSuccess(d: SessionDescription) { peer.setLocalDescription(Sdp(), d) }
        }, MediaConstraints())
        return screen.mediaProjection!!
    }

    fun setQuality(level: Int) {
        val s = sender ?: return
        val p = s.parameters
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        p.encodings.forEach {
            it.maxBitrateBps = when (level) { 0 -> 1_500_000; 2 -> 8_000_000; else -> 4_000_000 }
            it.maxFramerate = 30
        }
        s.setParameters(p)
    }

    /** Dipanggil untuk paket 20 (tawaran) dan 21 (jawaban). */
    @Synchronized fun onSdp(context: Context, channel: Channel, data: ByteArray) {
        val sdp = String(data, 1, data.size - 1)
        if (data[0].toInt() == OFFER) {
            close()
            val peer = connection(context, channel, ANSWER)
            peer.setRemoteDescription(object : Sdp() {
                override fun onSetSuccess() {
                    peer.createAnswer(object : Sdp() {
                        override fun onCreateSuccess(d: SessionDescription) { peer.setLocalDescription(Sdp(), d) }
                    }, MediaConstraints())
                }
            }, SessionDescription(SessionDescription.Type.OFFER, sdp))
        } else pc?.setRemoteDescription(Sdp(), SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    @Synchronized fun close() {
        runCatching { capturer?.stopCapture() }
        runCatching { pc?.dispose() }
        runCatching { capturer?.dispose() }
        runCatching { track?.dispose() }
        runCatching { source?.dispose() }
        runCatching { helper?.dispose() }
        pc = null; capturer = null; track = null; source = null; helper = null; sender = null
    }
}
