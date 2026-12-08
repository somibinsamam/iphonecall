package com.phonebridge

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.telecom.Call
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Simple call screen on the Xiaomi (needed because PhoneBridge is the default Phone app). */
class InCallActivity : Activity() {
    private lateinit var nameV: TextView
    private lateinit var statusV: TextView
    private lateinit var bridgeV: TextView
    private lateinit var answerB: Button
    private lateinit var rejectB: Button
    private lateinit var hangB: Button
    private lateinit var speakerB: Button
    private lateinit var muteB: Button
    private val refresh = Runnable { render() }
    private var dimmed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.rgb(11, 15, 20))
            setPadding(pad, pad * 3, pad, pad)
        }
        fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(0, pad / 3, 0, 0)
        }.also { root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

        nameV = text(30f, Color.WHITE, true)
        statusV = text(18f, Color.rgb(199, 210, 224))
        bridgeV = text(15f, Color.rgb(134, 239, 172))
        root.addView(android.view.View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        fun button(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 17f
            isAllCaps = false
            background = GradientDrawable().apply { cornerRadius = 40 * d; setColor(color) }
            setOnClickListener { onClick() }
        }.also {
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, (60 * d).toInt())
            lp.topMargin = (12 * d).toInt()
            root.addView(it, lp)
        }

        answerB = button("Answer here", Color.rgb(34, 197, 94)) { act { svc, key -> svc.answer(key) } }
        rejectB = button("Decline", Color.rgb(239, 68, 68)) { act { svc, key -> svc.reject(key) } }
        speakerB = button("Speaker", Color.rgb(38, 48, 65)) { CallService.instance?.let { it.speaker(!it.isSpeakerOn()) } }
        muteB = button("Mute", Color.rgb(38, 48, 65)) { CallService.instance?.let { it.mute(!it.isMuted()) } }
        hangB = button("End call", Color.rgb(239, 68, 68)) { act { svc, key -> svc.hangup(key) } }
        setContentView(root)
    }

    private fun act(f: (CallService, String) -> Unit) {
        val svc = CallService.instance ?: return
        val call = svc.primary() ?: return
        val key = svc.keyOf(call) ?: return
        f(svc, key)
    }

    override fun onResume() {
        super.onResume()
        CallService.addListener(refresh)
        render()
        // While this screen is on top, Android lets PhoneBridge use the microphone during the call.
        val gw = GatewayService.instance
        if (gw != null) gw.onInCallVisible() else GatewayService.ensureRunning(this)
    }

    override fun onPause() {
        CallService.removeListener(refresh)
        super.onPause()
    }

    @Suppress("DEPRECATION")
    private fun render() {
        val svc = CallService.instance
        val call = svc?.primary()
        if (svc == null || call == null) {
            finish()
            return
        }
        val number = svc.numberOf(call)
        nameV.text = Contacts.name(this, number) ?: number ?: "Unknown number"
        val ringing = call.state == Call.STATE_RINGING
        statusV.text = when (call.state) {
            Call.STATE_RINGING -> "Incoming call"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "Calling…"
            Call.STATE_ACTIVE -> "On call"
            Call.STATE_HOLDING -> "On hold"
            Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "Call ended"
            else -> ""
        }
        val bridged = GatewayService.bridging
        bridgeV.text = when {
            bridged -> "🔗 Connected to your iPhone. Keep this phone in a quiet place."
            ringing && GatewayService.core?.online == true -> "Ringing on your iPhone too"
            else -> ""
        }
        answerB.visibility = if (ringing) android.view.View.VISIBLE else android.view.View.GONE
        rejectB.visibility = if (ringing) android.view.View.VISIBLE else android.view.View.GONE
        hangB.visibility = if (ringing) android.view.View.GONE else android.view.View.VISIBLE
        speakerB.visibility = if (ringing) android.view.View.GONE else android.view.View.VISIBLE
        muteB.visibility = if (ringing || bridged) android.view.View.GONE else android.view.View.VISIBLE
        speakerB.text = if (svc.isSpeakerOn()) "Speaker: on" else "Speaker: off"
        muteB.text = if (svc.isMuted()) "Unmute" else "Mute"

        // Dim the screen while bridged to save battery (it must stay on for the microphone to work).
        if (bridged != dimmed) {
            dimmed = bridged
            val lp = window.attributes
            lp.screenBrightness = if (bridged) 0.05f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        }
    }
}
