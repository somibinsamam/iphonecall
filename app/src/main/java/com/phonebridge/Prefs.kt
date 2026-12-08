package com.phonebridge

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** All settings, stored on the Xiaomi only. */
object Prefs {
    // MediaRecorder.AudioSource values
    val SOURCES = listOf(
        6 to "Voice recognition (recommended)",
        1 to "Microphone",
        7 to "Voice communication",
        5 to "Camcorder",
        9 to "Unprocessed",
        4 to "Voice call (needs system access)",
    )

    // AudioAttributes usages
    val USAGES = listOf(
        2 to "Call audio (recommended)",
        1 to "Media",
    )

    val BROKERS = listOf(
        "hivemq" to "HiveMQ public (default)",
        "emqx" to "EMQX public",
        "custom" to "Custom",
    )

    fun p(ctx: Context): SharedPreferences = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private fun s(ctx: Context, k: String, def: String = "") = p(ctx).getString(k, def) ?: def

    fun token(ctx: Context) = s(ctx, "token")
    fun chatId(ctx: Context) = s(ctx, "chat")
    fun telegramOn(ctx: Context) = p(ctx).getBoolean("enabled", true)

    fun gatewayOn(ctx: Context) = p(ctx).getBoolean("gw", true)
    fun pageUrl(ctx: Context) = s(ctx, "page")
    fun broker(ctx: Context) = s(ctx, "broker", "hivemq")
    fun customHost(ctx: Context) = s(ctx, "bhost")
    fun customPort(ctx: Context) = s(ctx, "bport", "8883")
    fun customWss(ctx: Context) = s(ctx, "bwss")
    fun turnUrl(ctx: Context) = s(ctx, "turl")
    fun turnUser(ctx: Context) = s(ctx, "tuser")
    fun turnPass(ctx: Context) = s(ctx, "tpass")

    fun audioSource(ctx: Context) = p(ctx).getInt("src", 6)
    fun playUsage(ctx: Context) = p(ctx).getInt("usage", 2)
    fun swAec(ctx: Context) = p(ctx).getBoolean("swaec", true)
    fun hwAec(ctx: Context) = p(ctx).getBoolean("hwaec", false)

    /** The pairing key. Created on first use; shared with the iPhone through the pairing link. */
    fun key(ctx: Context): ByteArray {
        val cur = s(ctx, "key")
        val b = if (cur.isNotEmpty()) B64.dec(cur) else null
        if (b != null && b.size == 32) return b
        val k = Crypto.newKey()
        p(ctx).edit().putString("key", B64.enc(k)).apply()
        return k
    }

    fun resetKey(ctx: Context) {
        p(ctx).edit().putString("key", B64.enc(Crypto.newKey())).apply()
    }

    class Broker(val host: String, val port: Int, val tls: Boolean, val wss: String)

    fun brokerCfg(ctx: Context): Broker = when (broker(ctx)) {
        "emqx" -> Broker("broker.emqx.io", 8883, true, "wss://broker.emqx.io:8084/mqtt")
        "custom" -> {
            val port = customPort(ctx).trim().toIntOrNull() ?: 8883
            Broker(customHost(ctx).trim(), port, port != 1883, customWss(ctx).trim())
        }
        else -> Broker("broker.hivemq.com", 8883, true, "wss://broker.hivemq.com:8884/mqtt")
    }

    fun gatewayConfig(ctx: Context): GatewayConfig {
        val b = brokerCfg(ctx)
        return GatewayConfig(
            key(ctx), b.host, b.port, b.tls, b.wss,
            turnUrl(ctx).trim(), turnUser(ctx).trim(), turnPass(ctx).trim(), pageUrl(ctx).trim(),
        )
    }
}

/** Recent SMS (in and out) so the iPhone can show them when it connects. */
object SmsStore {
    private const val MAX = 60

    @Synchronized
    fun add(ctx: Context, number: String, body: String, at: Long, dir: String) {
        val arr = load(ctx)
        val o = JSONObject().put(if (dir == "in") "from" else "to", number).put("body", body).put("at", at).put("dir", dir)
        Contacts.name(ctx, number)?.let { o.put("name", it) }
        val out = JSONArray().put(o)
        for (i in 0 until minOf(arr.length(), MAX - 1)) out.put(arr.get(i))
        Prefs.p(ctx).edit().putString("sms", out.toString()).apply()
    }

    @Synchronized
    fun list(ctx: Context): JSONArray = load(ctx)

    private fun load(ctx: Context): JSONArray = try {
        JSONArray(Prefs.p(ctx).getString("sms", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }
}
