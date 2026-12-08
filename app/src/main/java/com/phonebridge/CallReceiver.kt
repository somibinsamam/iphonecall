package com.phonebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Telegram call alerts for when PhoneBridge is NOT the default Phone app.
 * (When it is, CallService and the gateway handle calls instead.)
 */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (isDefaultDialer(ctx)) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
        val p = Prefs.p(ctx)
        val now = SimpleDateFormat("hh:mm a", Locale.ENGLISH).format(Date())

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (number == null) return
                if (p.getString("ringing", null) == number) return // duplicate broadcast
                p.edit().putString("ringing", number).putBoolean("answered", false).apply()
                Outbox.add(ctx, "📞 Incoming call: ${Contacts.who(ctx, number)}\n🕒 $now")
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> p.edit().putBoolean("answered", true).apply()
            TelephonyManager.EXTRA_STATE_IDLE -> {
                val ringing = p.getString("ringing", null) ?: return
                val answered = p.getBoolean("answered", false)
                p.edit().remove("ringing").remove("answered").apply()
                if (!answered) Outbox.add(ctx, "❌ Missed call: ${Contacts.who(ctx, ringing)}\n🕒 $now")
            }
        }
    }

    companion object {
        fun isDefaultDialer(ctx: Context): Boolean = try {
            ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage == ctx.packageName
        } catch (e: Exception) {
            false
        }
    }
}
