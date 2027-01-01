package com.senanggo.rider.core.call

import android.content.Context
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自建通话系统的 WebRTC 引擎封装(纯语音)。
 * 只信令与媒体,不感知业务;信令出口全部走回调交给 CallManager。
 */
class WebRtcEngine(
    context: Context,
    iceServers: List<PeerConnection.IceServer>,
    private val listener: Listener
) {
    interface Listener {
        fun onLocalSdp(sdp: SessionDescription)
        fun onLocalIce(candidate: IceCandidate)
        fun onIceConnected()
        fun onIceDisconnected()
        fun onPeerClosed()
    }

    private val factory: PeerConnectionFactory
    private val peerConnection: PeerConnection
    private val audioTrack: AudioTrack
    private val audioSource: AudioSource
    private val remoteDescriptionSet = AtomicBoolean(false)
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    @Volatile private var closed = false

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val encoderFactory = DefaultVideoEncoderFactory(null, false, false)
        val decoderFactory = DefaultVideoDecoderFactory(null)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        peerConnection = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> listener.onIceConnected()
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED -> listener.onIceDisconnected()
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let { listener.onLocalIce(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })!!

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        }
        audioSource = factory.createAudioSource(audioConstraints)
        audioTrack = factory.createAudioTrack("audio0", audioSource)
        peerConnection.addTrack(audioTrack, listOf("stream0"))
    }

    fun createOffer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        }
        peerConnection.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let { nonNull ->
                    peerConnection.setLocalDescription(SimpleSdpObserver(), nonNull)
                    listener.onLocalSdp(nonNull)
                }
            }
        }, constraints)
    }

    fun createAnswer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        }
        peerConnection.createAnswer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                sdp?.let { nonNull ->
                    peerConnection.setLocalDescription(SimpleSdpObserver(), nonNull)
                    listener.onLocalSdp(nonNull)
                }
            }
        }, constraints)
    }

    fun setRemoteOffer(sdp: String) {
        setRemote(SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    fun setRemoteAnswer(sdp: String) {
        setRemote(SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun setRemote(desc: SessionDescription) {
        peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionSet.set(true)
                synchronized(pendingRemoteIce) {
                    pendingRemoteIce.forEach { peerConnection.addIceCandidate(it) }
                    pendingRemoteIce.clear()
                }
            }
        }, desc)
    }

    fun addRemoteIce(candidate: IceCandidate) {
        if (!remoteDescriptionSet.get()) {
            synchronized(pendingRemoteIce) { pendingRemoteIce.add(candidate) }
            return
        }
        peerConnection.addIceCandidate(candidate)
    }

    fun setMuted(muted: Boolean) {
        audioTrack.setEnabled(!muted)
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { peerConnection.dispose() }
        runCatching { audioSource.dispose() }
        runCatching { factory.dispose() }
        listener.onPeerClosed()
    }

    open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    companion object {
        fun parseIceServers(json: List<JSONObject>): List<PeerConnection.IceServer> {
            val out = mutableListOf<PeerConnection.IceServer>()
            for (entry in json) {
                val urls = mutableListOf<String>()
                val arr = entry.optJSONArray("urls")
                if (arr != null) {
                    for (i in 0 until arr.length()) urls.add(arr.optString(i))
                } else {
                    entry.optString("urls").takeIf { it.isNotBlank() }?.let { urls.add(it) }
                }
                if (urls.isEmpty()) continue
                val builder = PeerConnection.IceServer.builder(urls)
                val username = entry.optString("username")
                val credential = entry.optString("credential")
                if (username.isNotBlank()) builder.setUsername(username)
                if (credential.isNotBlank()) builder.setPassword(credential)
                out.add(builder.createIceServer())
            }
            return out
        }
    }
}
