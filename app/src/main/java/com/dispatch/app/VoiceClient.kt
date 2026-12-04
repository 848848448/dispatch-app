package com.dispatch.app

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit

/**
 * Voice client for the Dispatch talk channel.
 *
 * Talks to the same VoiceRoom Durable Object as the console Talk Channel:
 *  - WebSocket: wss://<BASE>/api/voice/ws?token=<session token>
 *  - Messages use field "t": welcome {id}, presence {peers,talker,talkerName},
 *    floor {talker,talkerName}, floor_denied, floor_cut, ring {from,announce},
 *    signal {from,data}. Client sends: signal {to,data}, floor_want,
 *    floor_release, floor_take (dispatcher), ring_all (dispatcher), ping.
 *  - Mesh WebRTC: the peer with the smaller id offers. The mic track is
 *    enabled ONLY while this client holds the floor.
 *  - Gateway mode (dispatcher only): holds the floor whenever the channel is
 *    free and routes audio through the speaker, so one radio cabled / paired
 *    to this phone bridges the whole RF fleet into the app channel.
 * Nothing is recorded or stored.
 */
class VoiceClient(
    private val ctx: Context,
    private val token: String,
    private val isDispatcher: Boolean,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(text: String)
        fun onPeers(peers: List<Peer>, talkerId: String?)
        fun onRing(from: String)
    }
    data class Peer(val id: String, val name: String, val role: String)

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var ws: WebSocket? = null
    private var wantJoin = false
    private var reconnects = 0
    private var myId: String? = null
    private var peers: List<Peer> = emptyList()
    private var talkerId: String? = null
    private var talkerName: String? = null
    private var gatewayOn = false
    private var gatewayRetry: Runnable? = null

    private var factory: PeerConnectionFactory? = null
    private var audioTrack: AudioTrack? = null
    private val pcs = HashMap<String, PeerConnection>()

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun connect() {
        wantJoin = true
        reconnects = 0
        initWebRtc()
        openWs()
    }

    fun disconnect() {
        wantJoin = false
        gatewayRetry?.let { main.removeCallbacks(it) }
        try { ws?.close(1000, "bye") } catch (e: Exception) {}
        ws = null
        dropAllPcs()
        try { audioTrack?.setEnabled(false) } catch (e: Exception) {}
        restoreAudioRoute()
    }

    // ---------------- WebRTC setup ----------------
    private fun initWebRtc() {
        if (factory != null) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx)
                .setEnableInternalTracer(false).createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()
        val src = factory!!.createAudioSource(MediaConstraints())
        audioTrack = factory!!.createAudioTrack("ARDAMSa0", src)
        audioTrack?.setEnabled(false)
    }

    // ---------------- WebSocket / signaling ----------------
    private fun openWs() {
        val url = Api.BASE.replace("https://", "wss://") + "/api/voice/ws?token=" + token
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnects = 0
                main.post { listener.onStatus("Connected — channel is quiet.") }
            }
            override fun onMessage(ws: WebSocket, text: String) {
                main.post { onMsg(JSONObject(text)) }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                scheduleReconnect()
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        main.post { listener.onStatus("Connection lost — reconnecting…") }
        dropAllPcs()
        if (!wantJoin || reconnects >= 5) return
        reconnects++
        main.postDelayed({ if (wantJoin) openWs() }, 3000)
    }

    private fun send(o: JSONObject) {
        try { ws?.send(o.toString()) } catch (e: Exception) {}
    }

    private fun onMsg(m: JSONObject) {
        when (m.optString("t")) {
            "welcome" -> myId = m.optString("id")
            "presence" -> {
                peers = parsePeers(m.optJSONArray("peers"))
                talkerId = if (m.isNull("talker")) null else m.optString("talker")
                talkerName = m.optString("talkerName")
                syncPeers()
                applyMic()
                listener.onPeers(peers, talkerId)
                maybeGatewayTake()
            }
            "floor" -> {
                talkerId = if (m.isNull("talker")) null else m.optString("talker")
                talkerName = m.optString("talkerName")
                applyMic()
                listener.onPeers(peers, talkerId)
                maybeGatewayTake()
            }
            "floor_denied" -> {
                applyMic()
                main.post { listener.onStatus("Channel busy — " + (m.optString("talkerName", "someone")) + " is talking.") }
            }
            "floor_cut" -> {
                applyMic()
                main.post { listener.onStatus("Dispatch override — you were cut off.") }
            }
            "ring" -> {
                AlertTone.play(ctx)
                main.post { listener.onRing(m.optString("from", "Dispatch")) }
            }
            "signal" -> onSignal(m.optString("from"), m.optJSONObject("data"))
        }
    }

    private fun parsePeers(a: org.json.JSONArray?): List<Peer> {
        val out = ArrayList<Peer>()
        if (a == null) return out
        for (i in 0 until a.length()) {
            val p = a.optJSONObject(i) ?: continue
            out.add(Peer(p.optString("id"), p.optString("name"), p.optString("role")))
        }
        return out
    }

    // ---------------- floor ----------------
    fun requestFloor() { send(JSONObject().put("t", "floor_want")) }
    fun releaseFloor() {
        if (talkerId == myId) send(JSONObject().put("t", "floor_release"))
        applyMic()
    }
    fun takeFloor() { send(JSONObject().put("t", "floor_take")) }
    fun ringAll() { if (isDispatcher) send(JSONObject().put("t", "ring_all")) }

    private fun applyMic() {
        val hold = talkerId != null && talkerId == myId
        try { audioTrack?.setEnabled(hold) } catch (e: Exception) {}
    }

    // ---------------- gateway mode ----------------
    fun setGateway(on: Boolean) {
        gatewayOn = on
        if (on) {
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.isSpeakerphoneOn = true
                val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, max, 0)
            } catch (e: Exception) {}
            maybeGatewayTake()
        } else {
            gatewayRetry?.let { main.removeCallbacks(it) }
            releaseFloor()
            restoreAudioRoute()
        }
    }

    private fun maybeGatewayTake() {
        if (!gatewayOn || talkerId != null || myId == null) return
        gatewayRetry?.let { main.removeCallbacks(it) }
        gatewayRetry = Runnable { if (gatewayOn && talkerId == null) requestFloor() }
        main.postDelayed(gatewayRetry!!, 500)
    }

    private fun restoreAudioRoute() {
        try {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (e: Exception) {}
    }

    // ---------------- WebRTC mesh ----------------
    private fun syncPeers() {
        val me = myId ?: return
        val ids = peers.map { it.id }.toSet()
        for (p in peers) if (p.id != me && !pcs.containsKey(p.id)) makePc(p.id, me < p.id)
        for (k in pcs.keys.toList()) if (!ids.contains(k)) dropPc(k)
    }

    private fun makePc(id: String, initiator: Boolean) {
        val f = factory ?: return
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        )
        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onIceCandidate(c: IceCandidate) {
                val cand = JSONObject().put("candidate", c.sdp).put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex)
                send(JSONObject().put("t", "signal").put("to", id).put("data", JSONObject().put("candidate", cand)))
            }
            override fun onAddStream(stream: MediaStream) {}
            override fun onTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {}
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(dc: org.webrtc.DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {}
        }) ?: return
        pcs[id] = pc
        try {
            audioTrack?.let { pc.addTrack(it, listOf("ARDAMS")) }
        } catch (e: Exception) {}
        if (initiator) {
            val mc = MediaConstraints()
            mc.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            pc.createOffer(object : org.webrtc.SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    pc.setLocalDescription(object : org.webrtc.SdpObserver {
                        override fun onCreateSuccess(s: SessionDescription) {}
                        override fun onSetSuccess() {
                            send(JSONObject().put("t", "signal").put("to", id).put("data",
                                JSONObject().put("sdp", JSONObject().put("type", "offer").put("sdp", sdp.description))))
                        }
                        override fun onCreateFailure(e: String) {}
                        override fun onSetFailure(e: String) {}
                    }, sdp)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(e: String) {}
                override fun onSetFailure(e: String) {}
            }, mc)
        }
    }

    private fun onSignal(from: String, data: JSONObject?) {
        if (data == null) return
        var pc = pcs[from]
        if (pc == null) { makePc(from, false); pc = pcs[from] }
        if (pc == null) return
        try {
            if (data.has("sdp")) {
                val s = data.getJSONObject("sdp")
                val type = SessionDescription.Type.fromCanonicalForm(s.getString("type"))
                val desc = SessionDescription(type, s.getString("sdp"))
                pc.setRemoteDescription(object : org.webrtc.SdpObserver {
                    override fun onCreateSuccess(sdp: SessionDescription) {}
                    override fun onSetSuccess() {
                        if (type == SessionDescription.Type.OFFER) {
                            val mc = MediaConstraints()
                            mc.mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                            pc.createAnswer(object : org.webrtc.SdpObserver {
                                override fun onCreateSuccess(ans: SessionDescription) {
                                    pc.setLocalDescription(object : org.webrtc.SdpObserver {
                                        override fun onCreateSuccess(s: SessionDescription) {}
                                        override fun onSetSuccess() {
                                            send(JSONObject().put("t", "signal").put("to", from).put("data",
                                                JSONObject().put("sdp", JSONObject().put("type", "answer").put("sdp", ans.description))))
                                        }
                                        override fun onCreateFailure(e: String) {}
                                        override fun onSetFailure(e: String) {}
                                    }, ans)
                                }
                                override fun onSetSuccess() {}
                                override fun onCreateFailure(e: String) {}
                                override fun onSetFailure(e: String) {}
                            }, mc)
                        }
                    }
                    override fun onCreateFailure(e: String) {}
                    override fun onSetFailure(e: String) {}
                }, desc)
            } else if (data.has("candidate")) {
                val c = data.getJSONObject("candidate")
                pc.addIceCandidate(IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate")))
            }
        } catch (e: Exception) {}
    }

    private fun dropPc(id: String) {
        try { pcs[id]?.close() } catch (e: Exception) {}
        pcs.remove(id)
    }

    private fun dropAllPcs() {
        for (k in pcs.keys.toList()) dropPc(k)
    }

    fun myId(): String? = myId
    fun talkerId(): String? = talkerId
    fun talkerName(): String? = talkerName
}
