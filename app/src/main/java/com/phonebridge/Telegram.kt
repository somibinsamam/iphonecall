package com.phonebridge

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object Telegram {
    class Result(val code: Int, val error: String?) {
        val ok get() = code == 200
    }

    /** Blocking send. code 0 = network error. */
    fun send(token: String, chatId: String, text: String, buttonText: String? = null, buttonUrl: String? = null): Result = try {
        val conn = URL("https://api.telegram.org/bot$token/sendMessage").openConnection() as HttpURLConnection
        var body = "chat_id=" + enc(chatId) + "&text=" + enc(text) + "&disable_web_page_preview=true"
        if (!buttonText.isNullOrEmpty() && !buttonUrl.isNullOrEmpty()) {
            val kb = JSONObject().put(
                "inline_keyboard",
                JSONArray().put(JSONArray().put(JSONObject().put("text", buttonText).put("url", buttonUrl))),
            )
            body += "&reply_markup=" + enc(kb.toString())
        }
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code == 200) Result(200, null)
        else Result(code, "HTTP $code: " + (conn.errorStream?.bufferedReader()?.readText() ?: ""))
    } catch (e: Exception) {
        Result(0, e.message ?: e.toString())
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/**
 * Telegram messages waiting to be sent. Survives restarts and retries when the internet comes back.
 */
object Outbox {
    private const val JOB_ID = 7001

    fun add(ctx: Context, text: String, buttonText: String? = null, buttonUrl: String? = null) {
        if (!Prefs.telegramOn(ctx) || Prefs.token(ctx).isBlank() || Prefs.chatId(ctx).isBlank()) return
        synchronized(this) {
            val arr = load(ctx)
            val o = JSONObject().put("text", text)
            if (buttonText != null && buttonUrl != null) o.put("bt", buttonText).put("bu", buttonUrl)
            arr.put(o)
            while (arr.length() > 100) arr.remove(0)
            save(ctx, arr)
        }
        Thread { flush(ctx.applicationContext) }.start()
        schedule(ctx)
    }

    /** Sends everything it can. Returns true when the outbox is empty. */
    fun flush(ctx: Context): Boolean = synchronized(this) {
        val token = Prefs.token(ctx)
        val chat = Prefs.chatId(ctx)
        var arr = load(ctx)
        while (arr.length() > 0) {
            val o = arr.getJSONObject(0)
            var r = Telegram.send(token, chat, o.getString("text"), o.optString("bt", ""), o.optString("bu", ""))
            if (!r.ok && r.code in 400..499 && r.code != 429 && o.has("bt")) {
                // Telegram refused the button (e.g. a bad web app address): send the text alone
                r = Telegram.send(token, chat, o.getString("text"))
            }
            if (r.ok || (r.code in 400..499 && r.code != 429)) {
                if (!r.ok) Log.w("PhoneBridge", "Telegram dropped a message: ${r.error}")
                arr = load(ctx)
                arr.remove(0)
                save(ctx, arr)
            } else {
                return@synchronized false
            }
        }
        true
    }

    fun schedule(ctx: Context) {
        try {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, OutboxJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(15_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            js.schedule(job)
        } catch (e: Exception) {
            Log.w("PhoneBridge", "Could not schedule Telegram retry", e)
        }
    }

    private fun load(ctx: Context): JSONArray = try {
        JSONArray(Prefs.p(ctx).getString("outbox", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun save(ctx: Context, arr: JSONArray) {
        Prefs.p(ctx).edit().putString("outbox", arr.toString()).commit()
    }
}

class OutboxJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val done = Outbox.flush(applicationContext)
            jobFinished(params, !done)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}

object Contacts {
    fun name(ctx: Context, number: String?): String? {
        if (number.isNullOrBlank()) return null
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Exception) {
            null
        }
    }

    fun who(ctx: Context, number: String?): String {
        val n = number ?: "Unknown number"
        val name = name(ctx, number)
        return if (name != null) "$name ($n)" else n
    }
}
