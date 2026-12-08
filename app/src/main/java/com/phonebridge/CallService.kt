package com.phonebridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PhoneBridge as the default Phone app: Android hands every call to this service.
 * It reports calls to the gateway and lets the gateway (or the on-screen buttons) control them.
 */
class CallService : InCallService() {

    companion object {
        @Volatile var instance: CallService? = null
        private val listeners = CopyOnWriteArrayList<Runnable>()
        private val main = Handler(Looper.getMainLooper())

        fun addListener(r: Runnable) { listeners.add(r) }
        fun removeListener(r: Runnable) { listeners.remove(r) }
        fun notifyUi() { main.post { for (l in listeners) l.run() } }

        const val CHANNEL_CALLS = "calls"
        private const val NOTIF_RING = 2
    }

    private val keys = LinkedHashMap<Call, String>()
    private val incoming = HashMap<String, Boolean>()
    private val answered = HashSet<String>()
    private var seq = 0

    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            report(call, false)
            notifyUi()
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) = notifyUi()
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        val key = "c" + (++seq)
        @Suppress("DEPRECATION")
        val ringing = call.state == Call.STATE_RINGING
        keys[call] = key
        incoming[key] = ringing
        call.registerCallback(callback)
        GatewayService.ensureRunning(this)
        report(call, false)
        if (ringing) showRingNotification(call)
        try {
            startActivity(Intent(this, InCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            // the full-screen notification is the fallback
        }
        notifyUi()
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        report(call, true)
        val key = keys.remove(call)
        if (key != null) { incoming.remove(key); answered.remove(key) }
        if (keys.isEmpty()) cancelRingNotification()
        notifyUi()
        super.onCallRemoved(call)
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) = notifyUi()

    private fun report(call: Call, removed: Boolean) {
        val key = keys[call] ?: return
        @Suppress("DEPRECATION")
        val s = call.state
        if (s == Call.STATE_SELECT_PHONE_ACCOUNT) {
            pickSim(call)
            return
        }
        val state = if (removed) "ended" else when (s) {
            Call.STATE_RINGING -> "ringing"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "dialing"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_HOLDING -> "holding"
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "ended"
            else -> return
        }
        if (state != "ringing") cancelRingNotification()
        val isIn = incoming[key] ?: false
        val number = numberOf(call)
        val core = GatewayService.core
        if (core != null) {
            core.onCallState(key, isIn, number, state)
        } else if (isIn) {
            // Gateway is off: still send simple Telegram alerts
            if (state == "ringing" && !answered.contains(key + "r")) {
                answered.add(key + "r")
                Outbox.add(this, "📞 Incoming call: ${Contacts.who(this, number)}")
            }
            if (state == "active") answered.add(key)
            if (state == "ended" && !answered.contains(key) && answered.add(key)) {
                Outbox.add(this, "❌ Missed call: ${Contacts.who(this, number)}")
            }
        }
    }

    /** Dual SIM set to "ask every time": use the first SIM. */
    private fun pickSim(call: Call) {
        try {
            @Suppress("DEPRECATION")
            val list = call.details.extras?.getParcelableArrayList<PhoneAccountHandle>(Call.AVAILABLE_PHONE_ACCOUNTS)
            val first = list?.firstOrNull() ?: return
            call.phoneAccountSelected(first, false)
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- controls (main thread)

    /** Re-send every current call to the gateway (used when the gateway (re)starts mid-call). */
    fun resync() {
        for (c in keys.keys.toList()) report(c, false)
    }

    fun calls(): List<Call> = keys.keys.toList()
    fun keyOf(call: Call): String? = keys[call]
    fun isIncoming(call: Call): Boolean = incoming[keys[call]] ?: false

    /** The call to show on screen: ringing first, then active, then anything. */
    fun primary(): Call? {
        val all = calls()
        @Suppress("DEPRECATION")
        return all.firstOrNull { it.state == Call.STATE_RINGING }
            ?: all.firstOrNull { it.state == Call.STATE_ACTIVE }
            ?: all.firstOrNull()
    }

    private fun find(key: String): Call? = keys.entries.firstOrNull { it.value == key }?.key

    fun answer(key: String) { find(key)?.answer(VideoProfile.STATE_AUDIO_ONLY) }
    fun reject(key: String) { find(key)?.reject(false, null) }
    fun hangup(key: String) { find(key)?.disconnect() }

    fun dtmf(key: String, digit: Char) {
        val c = find(key) ?: return
        c.playDtmfTone(digit)
        main.postDelayed({ c.stopDtmfTone() }, 250)
    }

    fun speaker(on: Boolean) {
        setAudioRoute(if (on) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE)
    }

    @Suppress("DEPRECATION")
    fun isSpeakerOn(): Boolean = callAudioState?.route == CallAudioState.ROUTE_SPEAKER

    @Suppress("DEPRECATION")
    fun isMuted(): Boolean = callAudioState?.isMuted ?: false

    fun mute(on: Boolean) = setMuted(on)

    fun numberOf(call: Call): String? = try {
        call.details?.handle?.schemeSpecificPart
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- incoming call notification

    private fun showRingNotification(call: Call) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_CALLS, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                },
            )
            val pi = PendingIntent.getActivity(
                this, 0, Intent(this, InCallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = Notification.Builder(this, CHANNEL_CALLS)
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setContentTitle("Incoming call")
                .setContentText(Contacts.who(this, numberOf(call)))
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build()
            nm.notify(NOTIF_RING, n)
        } catch (e: Exception) {
        }
    }

    private fun cancelRingNotification() {
        try { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_RING) } catch (e: Exception) {}
    }
}
