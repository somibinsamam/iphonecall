package com.phonebridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.util.Log
import org.json.JSONArray

/**
 * Always-on foreground service that keeps the gateway connected so the iPhone can reach the Xiaomi.
 */
class GatewayService : Service() {

    companion object {
        const val ACTION_RELOAD = "com.phonebridge.RELOAD"
        private const val CHANNEL = "gateway"
        private const val NOTIF_ID = 1

        // ServiceInfo.FOREGROUND_SERVICE_TYPE_* values
        private const val TYPE_PHONE_CALL = 4
        private const val TYPE_MICROPHONE = 128
        private const val TYPE_SPECIAL_USE = 1 shl 30

        @Volatile var instance: GatewayService? = null
        val core: GatewayCore? get() = instance?.core

        @Volatile var bridging = false
        @Volatile var lastLog = ""

        fun start(ctx: Context, reload: Boolean = false) {
            val i = Intent(ctx, GatewayService::class.java)
            if (reload) i.action = ACTION_RELOAD
            ctx.startForegroundService(i)
        }

        /** Best effort: start the gateway if it isn't running (e.g. after the app was killed). */
        fun ensureRunning(ctx: Context) {
            if (instance != null || !Prefs.gatewayOn(ctx)) return
            try { start(ctx) } catch (e: Exception) { Log.w("PhoneBridge", "Could not start gateway", e) }
        }
    }

    @Volatile var core: GatewayCore? = null
        private set
    private lateinit var thread: HandlerThread
    private lateinit var host: AndroidHost
    private var micForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        thread = HandlerThread("pb-core").apply { start() }
        host = AndroidHost(this, Handler(thread.looper))
        goForeground(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RELOAD || core == null) rebuild()
        return START_STICKY
    }

    override fun onDestroy() {
        core?.stop()
        core = null
        instance = null
        Handler(thread.looper).postDelayed({ thread.quitSafely() }, 1500) // let the offline message go out first
        super.onDestroy()
    }

    private fun rebuild() {
        core?.stop()
        core = null
        if (!Prefs.gatewayOn(this)) {
            lastLog = "Gateway is turned off"
            return
        }
        val cfg = Prefs.gatewayConfig(this)
        if (cfg.brokerHost.isBlank()) {
            lastLog = "Set a signal server first"
            return
        }
        val media = WebRtcMedia(
            this, Prefs.audioSource(this), Prefs.playUsage(this), Prefs.swAec(this), Prefs.hwAec(this),
            cfg.turnUrl, cfg.turnUser, cfg.turnPass,
        ) { msg -> host.log(msg) }
        core = GatewayCore(cfg, host, media).also { it.start() }
        Handler(Looper.getMainLooper()).post { CallService.instance?.resync() }
    }

    /** Called when the in-call screen is visible: the right moment to (re)claim microphone access. */
    fun onInCallVisible() {
        if (!micForeground) goForeground(true)
    }

    private fun goForeground(wantMic: Boolean) {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTIF_ID, n)
            micForeground = true
            return
        }
        // Android 14+ needs a type for every foreground service; "special use" keeps the gateway online.
        val base = if (Build.VERSION.SDK_INT >= 34) TYPE_SPECIAL_USE else 0
        val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val attempts = ArrayList<Int>()
        if (wantMic && hasMic) {
            attempts.add(base or TYPE_MICROPHONE or TYPE_PHONE_CALL)
            attempts.add(base or TYPE_MICROPHONE)
        }
        attempts.add(base)
        for (types in attempts) {
            try {
                startForeground(NOTIF_ID, n, types)
                micForeground = (types and TYPE_MICROPHONE) != 0
                return
            } catch (e: Exception) {
                Log.w("PhoneBridge", "startForeground($types) refused: ${e.message}")
            }
        }
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(NotificationChannel(CHANNEL, "Gateway", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_forward)
            .setContentTitle("PhoneBridge is on")
            .setContentText("Calls and SMS are forwarded to your iPhone")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}

/** The gateway's view of this phone. Everything runs on the gateway thread ([handler]). */
class AndroidHost(private val ctx: Context, private val handler: Handler) : GatewayHost {
    private val main = Handler(Looper.getMainLooper())

    override fun post(r: Runnable) { handler.post(r) }
    override fun postDelayed(r: Runnable, ms: Long) { handler.postDelayed(r, ms) }

    // Telecom calls are made on the main thread
    override fun answerCall(key: String) { main.post { CallService.instance?.answer(key) } }
    override fun rejectCall(key: String) { main.post { CallService.instance?.reject(key) } }
    override fun hangupCall(key: String) { main.post { CallService.instance?.hangup(key) } }
    override fun dtmf(key: String, digit: Char) { main.post { CallService.instance?.dtmf(key, digit) } }

    override fun dial(number: String): String? {
        return try {
            val tm = ctx.getSystemService(TelecomManager::class.java) ?: return "Telephony is not available"
            if (tm.defaultDialerPackage != ctx.packageName) return "PhoneBridge is not the default Phone app on the Xiaomi"
            if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                return "Phone permission is not granted on the Xiaomi"
            }
            val extras = Bundle()
            extras.putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, true)
            try {
                val accounts = tm.callCapablePhoneAccounts
                if (accounts.isNotEmpty()) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accounts[0])
            } catch (e: SecurityException) {
            }
            tm.placeCall(Uri.fromParts("tel", number, null), extras)
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }

    override fun setBridgeAudio(on: Boolean) {
        GatewayService.bridging = on
        main.post {
            CallService.instance?.speaker(on)
            if (on) maxVolume()
            CallService.notifyUi()
        }
    }

    private fun maxVolume() {
        try {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            for (stream in intArrayOf(AudioManager.STREAM_VOICE_CALL, AudioManager.STREAM_MUSIC)) {
                am.setStreamVolume(stream, am.getStreamMaxVolume(stream), 0)
            }
        } catch (e: Exception) {
            log("Could not raise the volume: ${e.message}")
        }
    }

    override fun sendSms(to: String, body: String): String? {
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return "SMS permission is not granted on the Xiaomi"
        }
        return try {
            val sm: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
                ctx.getSystemService(SmsManager::class.java) ?: SmsManager.getDefault()
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = sm.divideMessage(body)
            if (parts.size > 1) sm.sendMultipartTextMessage(to, null, parts, null, null)
            else sm.sendTextMessage(to, null, body, null, null)
            SmsStore.add(ctx, to, body, System.currentTimeMillis(), "out")
            null
        } catch (e: Exception) {
            e.message ?: e.toString()
        }
    }

    override fun recentSms(): JSONArray = SmsStore.list(ctx)

    override fun battery(): Int = try {
        ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    } catch (e: Exception) {
        -1
    }

    override fun contactName(number: String?): String? = Contacts.name(ctx, number)

    override fun telegram(text: String, buttonText: String?, buttonUrl: String?) = Outbox.add(ctx, text, buttonText, buttonUrl)

    override fun log(msg: String) {
        Log.i("PhoneBridge", msg)
        GatewayService.lastLog = msg
        CallService.notifyUi()
    }
}
