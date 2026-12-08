package com.phonebridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return

        // Long SMS arrive in several parts: join them per sender.
        val bySender = LinkedHashMap<String, StringBuilder>()
        var time = System.currentTimeMillis()
        for (p in parts) {
            val from = p.displayOriginatingAddress ?: "Unknown"
            bySender.getOrPut(from) { StringBuilder() }.append(p.displayMessageBody ?: "")
            time = p.timestampMillis
        }
        val ts = SimpleDateFormat("dd MMM, hh:mm a", Locale.ENGLISH).format(Date(time))

        for ((from, sb) in bySender) {
            val body = sb.toString()
            SmsStore.add(ctx, from, body, time, "in")
            Outbox.add(ctx, "💬 SMS from ${Contacts.who(ctx, from)}\n🕒 $ts\n\n$body")
            GatewayService.core?.onIncomingSms(from, body, time)
        }
    }
}
