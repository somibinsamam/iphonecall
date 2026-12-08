package com.phonebridge

import android.content.Context
import android.media.AudioAttributes
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Audio link between this phone and the iPhone (WebRTC, encrypted with DTLS-SRTP).
 * The microphone picks up the call from the loudspeaker; the iPhone's voice is played on the loudspeaker
 * so the call microphone sends it to the other person. WebRTC's echo canceller removes the iPhone's
 * own voice from what we send back.
 */
class WebRtcMedia(
    private val ctx: Context,
    private val audioSource: Int,
    private val playUsage: Int,
    private val softwareAec: Boolean,
    private val hardwareAec: Boolean,
    private val turnUrl: String,
    private val turnUser: String,
    private val turnPass: String,
    private val log: (String) -> Unit,
) : MediaBridge {

    companion object {
        private var initialized = false

        @Synchronized
        private fun init(ctx: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions(),
            )
            initialized = true
        }
    }

    private val exec = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var gen = 0
    @Volatile private var events: MediaBridge.Events? = null
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var connected = false
    private var answerSent = false
    private var failed = false
    @Volatile private var lastLevelAt = 0L

    override fun start(offerSdp: String, events: MediaBridge.Events) {
        exec.execute {
            release()
            val my = ++gen
            this.events = events
            try {
                init(ctx)
                val attrs = AudioAttributes.Builder()
                    .setUsage(playUsage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val a = JavaAudioDeviceModule.builder(ctx)
                    .setAudioSource(audioSource)
                    .setAudioAttributes(attrs)
                    .setUseHardwareAcousticEchoCanceler(hardwareAec)
                    .setUseHardwareNoiseSuppressor(false)
                    .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                        override fun onWebRtcAudioRecordInitError(errorMessage: String?) =
                            log("Microphone could not start: $errorMessage. Try another capture source.")

                        override fun onWebRtcAudioRecordStartError(
                            errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                            errorMessage: String?,
                        ) = log("Microphone could not start: $errorMessage. Try another capture source.")

                        override fun onWebRtcAudioRecordError(errorMessage: String?) = log("Microphone error: $errorMessage")
                    })
                    .setSamplesReadyCallback { samples -> onSamples(my, samples) }
                    .createAudioDeviceModule()
                adm = a
                val f = PeerConnectionFactory.builder().setAudioDeviceModule(a).createPeerConnectionFactory()
                factory = f

                val cfg = PeerConnection.RTCConfiguration(iceServers())
                cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                val p = f.createPeerConnection(cfg, Observer(my)) ?: throw IllegalStateException("could not create a peer connection")
                pc = p

                val mc = MediaConstraints()
                mc.mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", if (softwareAec) "true" else "false"))
                mc.mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mc.mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mc.mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                val s = f.createAudioSource(mc)
                source = s
                val t = f.createAudioTrack("pb-audio", s)
                track = t
                p.addTrack(t, listOf("pb"))

                p.setRemoteDescription(Sdp(my, "remote offer") { createAnswer(my) }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
            } catch (e: Throwable) {
                fail(my, "Audio setup failed on the Xiaomi: ${e.message}")
            }
        }
    }

    override fun stop() {
        exec.execute {
            gen++
            release()
        }
    }

    private fun createAnswer(my: Int) {
        val p = pc ?: return
        p.createAnswer(Sdp(my, "answer") { d ->
            if (d != null) p.setLocalDescription(Sdp(my, "local answer") { waitForCandidates(my) }, d)
        }, MediaConstraints())
    }

    /** Send the answer once ICE gathering is complete (or after 3 s with what we have). */
    private fun waitForCandidates(my: Int) {
        if (pc?.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) sendAnswer(my)
        else exec.schedule(Runnable { sendAnswer(my) }, 3, TimeUnit.SECONDS)
    }

    private fun sendAnswer(my: Int) {
        if (my != gen || answerSent) return
        val d = pc?.localDescription ?: return
        answerSent = true
        events?.onAnswer(d.description)
    }

    private fun fail(my: Int, reason: String) {
        exec.execute {
            if (my != gen || failed) return@execute
            failed = true
            log(reason)
            events?.onFailed(reason)
        }
    }

    private fun onSamples(my: Int, s: JavaAudioDeviceModule.AudioSamples) {
        val now = System.currentTimeMillis()
        if (now - lastLevelAt < 250) return
        lastLevelAt = now
        val d = s.data
        var sum = 0.0
        var n = 0
        var i = 0
        while (i + 1 < d.size) {
            val v = ((d[i + 1].toInt() shl 8) or (d[i].toInt() and 0xff)).toShort().toInt()
            sum += v.toDouble() * v
            n++
            i += 2
        }
        val rms = if (n > 0) Math.sqrt(sum / n) else 0.0
        val db = if (rms < 1.0) -90.0 else 20 * Math.log10(rms / 32768.0)
        val level = ((db + 60.0) / 60.0 * 100.0).coerceIn(0.0, 100.0).toInt()
        val ev = events
        if (my == gen && ev != null) ev.onLevel(level)
    }

    private fun iceServers(): List<PeerConnection.IceServer> {
        val list = ArrayList<PeerConnection.IceServer>()
        list.add(PeerConnection.IceServer.builder(listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")).createIceServer())
        val urls = turnUrl.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (urls.isNotEmpty()) {
            list.add(PeerConnection.IceServer.builder(urls).setUsername(turnUser).setPassword(turnPass).createIceServer())
        }
        return list
    }

    private fun release() {
        try { pc?.dispose() } catch (_: Throwable) {}
        pc = null
        try { track?.dispose() } catch (_: Throwable) {}
        track = null
        try { source?.dispose() } catch (_: Throwable) {}
        source = null
        try { factory?.dispose() } catch (_: Throwable) {}
        factory = null
        try { adm?.release() } catch (_: Throwable) {}
        adm = null
        events = null
        connected = false
        answerSent = false
        failed = false
    }

    private inner class Sdp(
        private val my: Int,
        private val what: String,
        private val onOk: (SessionDescription?) -> Unit,
    ) : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription?) { exec.execute { if (my == gen) onOk(d) } }
        override fun onSetSuccess() { exec.execute { if (my == gen) onOk(null) } }
        override fun onCreateFailure(error: String?) = fail(my, "Audio setup failed ($what): $error")
        override fun onSetFailure(error: String?) = fail(my, "Audio setup failed ($what): $error")
    }

    private inner class Observer(private val my: Int) : PeerConnection.Observer {
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            exec.execute {
                if (my != gen) return@execute
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        if (!connected) {
                            connected = true
                            events?.onConnected()
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED -> fail(my, "The audio connection to the iPhone failed.")
                    PeerConnection.IceConnectionState.DISCONNECTED -> exec.schedule(Runnable {
                        if (my == gen && pc?.iceConnectionState() == PeerConnection.IceConnectionState.DISCONNECTED) {
                            fail(my, "Lost the audio connection to the iPhone.")
                        }
                    }, 10, TimeUnit.SECONDS)
                    else -> {}
                }
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) exec.execute { sendAnswer(my) }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
    }
}
