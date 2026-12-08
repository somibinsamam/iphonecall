package com.phonebridge

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

const val GATEWAY_VERSION = "2.0.0"

/** Link that pairs the iPhone page with this gateway. The key travels in the #fragment, which browsers never send to the web server. */
fun buildPairingLink(cfg: GatewayConfig): String {
    fun url(s: String) = URLEncoder.encode(s.trim(), "UTF-8")
    val sb = StringBuilder(cfg.pageUrl.trim())
    sb.append("#k=").append(B64.enc(cfg.key))
    sb.append("&w=").append(url(cfg.wssUrl))
    if (cfg.turnUrl.isNotBlank()) {
        sb.append("&tu=").append(url(cfg.turnUrl))
        sb.append("&tn=").append(url(cfg.turnUser))
        sb.append("&tp=").append(url(cfg.turnPass))
    }
    return sb.toString()
}

/** What the gateway needs from the phone. Implemented by AndroidHost (and by a fake in tests). */
interface GatewayHost {
    /** Runs on the single thread that owns all gateway state. */
    fun post(r: Runnable)
    fun postDelayed(r: Runnable, ms: Long)
    fun answerCall(key: String)
    fun rejectCall(key: String)
    fun hangupCall(key: String)
    /** Places a mobile call. Returns null on success, or an error message. */
    fun dial(number: String): String?
    fun dtmf(key: String, digit: Char)
    /** Loudspeaker + volume on while a call is bridged to the iPhone. */
    fun setBridgeAudio(on: Boolean)
    /** Returns null on success, or an error message. */
    fun sendSms(to: String, body: String): String?
    fun recentSms(): JSONArray
    fun battery(): Int
    fun contactName(number: String?): String?
    fun telegram(text: String, buttonText: String?, buttonUrl: String?)
    fun log(msg: String)
}

/** The audio link to the iPhone (WebRTC on Android). */
interface MediaBridge {
    interface Events {
        fun onAnswer(sdp: String)
        fun onConnected()
        fun onFailed(reason: String)
        fun onLevel(level: Int)
    }

    fun start(offerSdp: String, events: Events)
    fun stop()
}

class GatewayConfig(
    val key: ByteArray,
    val brokerHost: String,
    val brokerPort: Int,
    val brokerTls: Boolean,
    val wssUrl: String,
    val turnUrl: String,
    val turnUser: String,
    val turnPass: String,
    val pageUrl: String,
)

/**
 * The gateway brain: talks to the iPhone page over MQTT (end-to-end encrypted), and connects
 * mobile calls on this phone to the iPhone through [MediaBridge].
 * All state is touched only on the host's thread (see [GatewayHost.post]).
 */
class GatewayCore(
    private val cfg: GatewayConfig,
    private val host: GatewayHost,
    private val media: MediaBridge,
) : Mqtt.Listener {

    private val base = "pbx/" + Crypto.topicId(cfg.key)
    val toGateway = "$base/gw"
    val toPhone = "$base/ph"
    val statusTopic = "$base/st"

    private class CallInfo(
        val key: String,
        val id: String,
        val dir: String,
        val number: String?,
        val name: String?,
        var status: String,
        var answered: Boolean = false,
    )

    private val calls = LinkedHashMap<String, CallInfo>()
    private val seen = LinkedHashSet<String>()
    private var pendingOutId: String? = null
    private var bridgeId: String? = null
    private var bridgeUp = false
    private var bridgeSeq = 0
    private var lastLevelAt = 0L
    private var stopped = false
    private val mqtt: Mqtt

    @Volatile var online = false
        private set

    init {
        val offline = Crypto.encrypt(cfg.key, statusJson(false).toString().toByteArray(Charsets.UTF_8))
        mqtt = Mqtt(
            cfg.brokerHost, cfg.brokerPort, cfg.brokerTls, "pbgw-" + Crypto.randomId(), 30,
            Mqtt.Will(statusTopic, offline.toByteArray(Charsets.UTF_8), true), this,
        )
    }

    fun start() {
        mqtt.start()
        scheduleStatus()
    }

    /** Clean shutdown: tell the iPhone we are offline. Safe to call from any thread. */
    fun stop() {
        host.post {
            stopped = true
            stopBridge()
            mqtt.publish(statusTopic, seal(statusJson(false)), true)
            mqtt.stop()
        }
    }

    // ------------------------------------------------------------------ MQTT

    override fun onConnected() = host.post {
        online = true
        host.log("Connected to ${cfg.brokerHost}")
        mqtt.subscribe(toGateway)
        publishStatus()
        sendState()
    }

    override fun onDisconnected(reason: String?) = host.post {
        online = false
        host.log("Signal server disconnected: $reason")
    }

    override fun onMessage(topic: String, payload: ByteArray) = host.post { handleRaw(topic, payload) }

    private fun handleRaw(topic: String, payload: ByteArray) {
        if (topic != toGateway || stopped) return
        val text = String(payload, Charsets.UTF_8)
        val plain = Crypto.decrypt(cfg.key, text)
        if (plain == null) {
            host.log("Ignored a message that is not encrypted with our key")
            return
        }
        val nonce = text.split('.')[1]
        if (!seen.add(nonce)) return
        if (seen.size > 500) seen.remove(seen.first())
        val msg = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { return }
        val ts = msg.optLong("ts", 0L)
        if (Math.abs(System.currentTimeMillis() - ts) > 5 * 60_000L) {
            host.log("Ignored an old message (${msg.optString("t")}); check the phone clocks")
            return
        }
        handle(msg)
    }

    private fun handle(m: JSONObject) {
        val id = m.optString("id")
        when (m.optString("t")) {
            "hello" -> sendState()
            "accept" -> onAccept(id, m.optString("sdp"))
            "decline" -> onDecline(id)
            "hangup" -> onHangup(id)
            "dial" -> onDial(id, m.optString("number"), m.optString("sdp"))
            "dtmf" -> {
                val c = byId(id)
                val d = m.optString("d")
                if (c != null && d.length == 1 && "0123456789*#".contains(d)) host.dtmf(c.key, d[0])
            }
            "sms" -> onSendSms(m.optString("rid"), m.optString("to"), m.optString("body"))
            else -> host.log("Unknown message: ${m.optString("t")}")
        }
    }

    // ------------------------------------------------------------------ calls from the iPhone

    private fun onAccept(id: String, sdp: String) {
        val c = byId(id)
        if (c == null || c.status != "ringing") {
            sendErr(id, "This call is no longer ringing.")
            return
        }
        if (bridgeId != null) {
            sendErr(id, "Another call is already connected to the iPhone.")
            return
        }
        host.log("iPhone is answering ${who(c)}")
        startBridge(id, sdp) {
            val cc = byId(id)
            if (cc != null && cc.status == "ringing") host.answerCall(cc.key)
        }
    }

    private fun onDecline(id: String) {
        val c = byId(id) ?: return
        c.answered = true // no "missed call" message for a call we chose to decline
        host.rejectCall(c.key)
    }

    private fun onHangup(id: String) {
        val c = byId(id)
        if (pendingOutId == id) pendingOutId = null
        if (bridgeId == id) stopBridge()
        if (c != null) {
            if (c.status == "ringing") { c.answered = true; host.rejectCall(c.key) } else host.hangupCall(c.key)
        }
    }

    private fun onDial(id: String, number: String, sdp: String) {
        val num = number.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (id.isEmpty() || num.isEmpty()) {
            sendErr(id, "That number is not valid.")
            return
        }
        if (bridgeId != null || calls.values.any { it.status != "ended" }) {
            sendErr(id, "The Xiaomi is already on a call.")
            return
        }
        host.log("iPhone is calling $num")
        startBridge(id, sdp) {
            pendingOutId = id
            val err = host.dial(num)
            if (err != null) {
                pendingOutId = null
                bridgeFailed(id, "Could not place the call: $err")
            } else {
                host.postDelayed(Runnable {
                    if (pendingOutId == id) {
                        pendingOutId = null
                        bridgeFailed(id, "The Xiaomi did not start the call. Is PhoneBridge the default Phone app?")
                    }
                }, 15_000)
            }
        }
    }

    private fun startBridge(id: String, offer: String, onUp: () -> Unit) {
        bridgeId = id
        bridgeUp = false
        val token = ++bridgeSeq
        media.start(offer, object : MediaBridge.Events {
            override fun onAnswer(sdp: String) = host.post {
                if (bridgeSeq == token) send(obj("sdp").put("id", id).put("sdp", sdp))
            }

            override fun onConnected() = host.post {
                if (bridgeSeq == token && !bridgeUp) {
                    bridgeUp = true
                    host.log("Audio link to iPhone is up")
                    onUp()
                }
            }

            override fun onFailed(reason: String) = host.post {
                if (bridgeSeq == token) bridgeFailed(id, reason)
            }

            override fun onLevel(level: Int) = host.post {
                val now = System.currentTimeMillis()
                if (bridgeSeq == token && now - lastLevelAt >= 1000) {
                    lastLevelAt = now
                    send(obj("lvl").put("id", id).put("v", level))
                }
            }
        })
        host.postDelayed(Runnable {
            if (bridgeSeq == token && !bridgeUp) {
                bridgeFailed(id, "Could not connect audio between the phones. Adding a TURN relay in the Xiaomi app usually fixes this.")
            }
        }, 20_000)
    }

    private fun bridgeFailed(id: String, reason: String) {
        host.log("Audio link failed: $reason")
        val wasUp = bridgeUp
        if (bridgeId == id) stopBridge()
        sendErr(id, reason)
        val c = byId(id)
        // don't leave the other person listening to silence
        if (c != null && wasUp && c.status != "ended") host.hangupCall(c.key)
    }

    private fun stopBridge() {
        if (bridgeId == null) return
        bridgeSeq++
        bridgeId = null
        bridgeUp = false
        media.stop()
        host.setBridgeAudio(false)
    }

    // ------------------------------------------------------------------ calls from this phone

    /**
     * Called by the phone for every call state change.
     * [state] is one of: ringing, dialing, active, holding, ended.
     */
    fun onCallState(key: String, incoming: Boolean, number: String?, state: String) = host.post {
        var c = calls[key]
        if (c == null) {
            if (state == "ended") return@post
            val pid = pendingOutId
            val id = if (!incoming && pid != null) pid.also { pendingOutId = null } else Crypto.randomId()
            c = CallInfo(key, id, if (incoming) "in" else "out", number, host.contactName(number), state)
            calls[key] = c
            if (incoming && state == "ringing") ringAlert(c)
        } else {
            if (c.status == state) return@post
            c.status = state
        }
        if (state == "active") c.answered = true
        if (c.id == bridgeId && (state == "active" || state == "dialing")) host.setBridgeAudio(true)
        send(callJson(c))
        if (state == "ended") {
            calls.remove(key)
            if (c.id == bridgeId) stopBridge()
            if (c.dir == "in" && !c.answered) host.telegram("❌ Missed call: ${who(c)}", null, null)
        }
    }

    fun onIncomingSms(from: String, body: String, at: Long) = host.post {
        val o = obj("smsin").put("from", from).put("body", body).put("at", at)
        host.contactName(from)?.let { o.put("name", it) }
        send(o)
    }

    private fun ringAlert(c: CallInfo) {
        val link = if (cfg.pageUrl.isNotBlank()) pairingLink() + "&c=" + c.id else null
        val text = "📞 Incoming call\n${who(c)}" + (if (link != null) "\nTap the button to answer on your iPhone." else "")
        host.telegram(text, if (link != null) "📞 Answer on iPhone" else null, link)
    }

    // ------------------------------------------------------------------ SMS from the iPhone

    private fun onSendSms(rid: String, to: String, body: String) {
        val num = to.filter { it.isDigit() || it == '+' }
        val ack = obj("smsack").put("rid", rid)
        if (num.isEmpty() || body.isBlank()) {
            send(ack.put("ok", false).put("msg", "Missing number or text"))
            return
        }
        val err = host.sendSms(num, body)
        send(ack.put("ok", err == null).put("msg", err ?: "Sent"))
    }

    // ------------------------------------------------------------------ helpers

    fun pairingLink(): String = buildPairingLink(cfg)

    private fun byId(id: String): CallInfo? = calls.values.firstOrNull { it.id == id }

    private fun who(c: CallInfo) = if (c.name != null) "${c.name} (${c.number ?: "?"})" else (c.number ?: "Unknown number")

    private fun callJson(c: CallInfo): JSONObject {
        val o = obj("call").put("id", c.id).put("dir", c.dir).put("status", c.status)
        c.number?.let { o.put("number", it) }
        c.name?.let { o.put("name", it) }
        return o
    }

    private fun sendState() {
        val arr = JSONArray()
        for (c in calls.values) arr.put(callJson(c))
        send(
            obj("state").put("calls", arr).put("sms", host.recentSms()).put("bat", host.battery())
                .put("ver", GATEWAY_VERSION),
        )
    }

    private fun sendErr(id: String, msg: String) = send(obj("err").put("id", id).put("msg", msg))

    private fun statusJson(on: Boolean) = obj("st").put("on", on).put("ts", System.currentTimeMillis())

    private fun publishStatus() {
        if (stopped) return
        mqtt.publish(statusTopic, seal(statusJson(true).put("bat", host.battery())), true)
    }

    private fun scheduleStatus() {
        host.postDelayed(Runnable {
            if (stopped) return@Runnable
            publishStatus()
            scheduleStatus()
        }, 5 * 60_000L)
    }

    private fun obj(t: String) = JSONObject().put("t", t)

    private fun seal(o: JSONObject) = Crypto.encrypt(cfg.key, o.toString().toByteArray(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)

    private fun send(o: JSONObject) {
        if (stopped) return
        o.put("ts", System.currentTimeMillis())
        mqtt.publish(toPhone, seal(o), false)
    }
}
