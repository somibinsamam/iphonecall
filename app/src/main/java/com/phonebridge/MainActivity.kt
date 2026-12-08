package com.phonebridge

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val perms: Array<String> by lazy {
        val l = arrayListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.RECORD_AUDIO,
        )
        if (Build.VERSION.SDK_INT >= 33) l.add("android.permission.POST_NOTIFICATIONS")
        l.toTypedArray()
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private lateinit var checklist: TextView
    private lateinit var logV: TextView
    private lateinit var dialNum: EditText
    private lateinit var token: EditText
    private lateinit var chat: EditText
    private lateinit var tgOn: Switch
    private lateinit var gwOn: Switch
    private lateinit var page: EditText
    private lateinit var broker: Spinner
    private lateinit var customBox: LinearLayout
    private lateinit var bHost: EditText
    private lateinit var bPort: EditText
    private lateinit var bWss: EditText
    private lateinit var turnUrl: EditText
    private lateinit var turnUser: EditText
    private lateinit var turnPass: EditText
    private lateinit var src: Spinner
    private lateinit var usage: Spinner
    private lateinit var swAec: CheckBox
    private lateinit var hwAec: CheckBox
    private var density = 1f

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        density = resources.displayMetrics.density
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        GatewayService.ensureRunning(this) // started while visible, so it may use the microphone later
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        refresh()
        GatewayService.start(this, reload = true)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        refresh()
        if (requestCode == REQ_DIALER && !isDefaultDialer()) {
            toast("Not changed. Open Settings → Apps → Default apps → Phone app, and pick PhoneBridge.")
        }
    }

    private fun handleIntent(i: Intent?) {
        val data = i?.data ?: return
        if (data.scheme == "tel") dialNum.setText(data.schemeSpecificPart)
    }

    // ------------------------------------------------------------------ UI

    private fun dp(v: Int) = (v * density).toInt()

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(40))
        }

        heading("PhoneBridge", 26f)
        note("Turns this Xiaomi into a gateway: calls and SMS reach your iPhone over the internet.")

        section("Status")
        checklist = note("")
        logV = note("")

        section("Call from this phone")
        dialNum = field("Number", "", InputType.TYPE_CLASS_PHONE)
        button("Call") { placeLocalCall() }

        section("Setup (do once, in order)")
        button("1. Allow permissions") { requestPermissions(perms, REQ_PERMS) }
        button("2. Make PhoneBridge the default Phone app") { requestDialer() }
        button("3. Turn on PhoneBridge in Accessibility") {
            toast("Find PhoneBridge in the list (it may be under Downloaded apps) and turn it on.")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("4. Let it run in the background (battery)") { batterySettings() }
        button("5. Xiaomi: turn on Autostart") { miuiAutostart() }
        button("6. Xiaomi: allow pop-ups and lock screen") { miuiOtherPermissions() }

        section("Telegram (alerts)")
        token = field("Bot token", Prefs.token(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        chat = field("Your chat ID", Prefs.chatId(this), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED)
        tgOn = toggle("Send alerts to Telegram", Prefs.telegramOn(this))
        button("Send test message") { testTelegram() }

        section("iPhone app")
        note("Your web app address from GitHub Pages, for example https://yourname.github.io/PhoneBridge/")
        page = field("https://yourname.github.io/PhoneBridge/", Prefs.pageUrl(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        gwOn = toggle("Gateway on", Prefs.gatewayOn(this))
        button("Send pairing link to Telegram") { sendPairing() }
        button("Copy pairing link") { copyPairing() }
        button("Reset pairing (new key)") {
            Prefs.resetKey(this)
            save()
            toast("New key made. Send the new pairing link to your iPhone.")
        }

        section("Connection (advanced)")
        note("Signal server: only passes small encrypted messages. Calls go directly between the phones.")
        broker = spinner(Prefs.BROKERS.map { it.second }, Prefs.BROKERS.indexOfFirst { it.first == Prefs.broker(this) }.coerceAtLeast(0))
        customBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(customBox)
        bHost = field("Broker host", Prefs.customHost(this), InputType.TYPE_CLASS_TEXT, customBox)
        bPort = field("TLS port (8883)", Prefs.customPort(this), InputType.TYPE_CLASS_NUMBER, customBox)
        bWss = field("WebSocket URL for iPhone (wss://…)", Prefs.customWss(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, customBox)
        broker.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                customBox.visibility = if (Prefs.BROKERS[position].first == "custom") View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        note("TURN relay (optional): fixes calls that connect but have no audio on some mobile networks.")
        turnUrl = field("turn:host:3478 (comma separated)", Prefs.turnUrl(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        turnUser = field("TURN username", Prefs.turnUser(this), InputType.TYPE_CLASS_TEXT)
        turnPass = field("TURN password", Prefs.turnPass(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)

        section("Call audio (advanced)")
        note("If the iPhone hears nothing during a call, try another capture source. The meter on the iPhone call screen shows what the Xiaomi hears.")
        src = spinner(Prefs.SOURCES.map { it.second }, Prefs.SOURCES.indexOfFirst { it.first == Prefs.audioSource(this) }.coerceAtLeast(0))
        usage = spinner(Prefs.USAGES.map { "Play iPhone voice as: " + it.second }, Prefs.USAGES.indexOfFirst { it.first == Prefs.playUsage(this) }.coerceAtLeast(0))
        swAec = check("Echo cancelling (recommended)", Prefs.swAec(this))
        hwAec = check("Use the phone's built-in echo cancelling too", Prefs.hwAec(this))

        val saveB = button("Save and restart gateway") { save() }
        saveB.background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.rgb(59, 130, 246)) }
        saveB.setTextColor(Color.WHITE)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun heading(t: String, size: Float) = TextView(this).apply {
        text = t
        textSize = size
        setTypeface(null, Typeface.BOLD)
    }.also { root.addView(it) }

    private fun section(t: String) = TextView(this).apply {
        text = t
        textSize = 18f
        setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(22), 0, dp(4))
    }.also { root.addView(it) }

    private fun note(t: String) = TextView(this).apply {
        text = t
        textSize = 14f
        setPadding(0, dp(4), 0, dp(4))
    }.also { root.addView(it) }

    private fun field(hint: String, value: String, type: Int, parent: LinearLayout = root) = EditText(this).apply {
        this.hint = hint
        setText(value)
        inputType = type
        setSingleLine(true)
    }.also { parent.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t
        isAllCaps = false
        setOnClickListener { onClick() }
    }.also {
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.topMargin = dp(6)
        root.addView(it, lp)
    }

    private fun toggle(t: String, on: Boolean) = Switch(this).apply {
        text = t
        isChecked = on
        setPadding(0, dp(10), 0, dp(10))
    }.also { root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private fun check(t: String, on: Boolean) = CheckBox(this).apply {
        text = t
        isChecked = on
    }.also { root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }

    private fun spinner(items: List<String>, selected: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(selected)
    }.also {
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.topMargin = dp(6)
        root.addView(it, lp)
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ status

    private fun refresh() {
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val pm = getSystemService(PowerManager::class.java)
        val core = GatewayService.core
        fun line(ok: Boolean, t: String) = (if (ok) "✅ " else "⚠️ ") + t
        val gw = when {
            !Prefs.gatewayOn(this) -> line(false, "Gateway is off")
            core == null -> line(false, "Gateway not running. Tap Save.")
            core.online -> line(true, "Gateway connected. iPhone can reach this phone.")
            else -> line(false, "Gateway connecting… (check the internet)")
        }
        checklist.text = listOf(
            line(missing.isEmpty(), if (missing.isEmpty()) "Permissions allowed" else "Some permissions are missing (step 1)"),
            line(isDefaultDialer(), if (isDefaultDialer()) "Default Phone app" else "Not the default Phone app (step 2): calls can't be bridged"),
            line(a11yOn(), if (a11yOn()) "Accessibility on" else "Accessibility off (step 3): call audio may be silent"),
            line(pm?.isIgnoringBatteryOptimizations(packageName) == true, "Battery: unrestricted"),
            line(Prefs.token(this).isNotBlank() && Prefs.chatId(this).isNotBlank(), "Telegram set up"),
            line(Prefs.pageUrl(this).startsWith("https://"), "iPhone web app address set"),
            gw,
        ).joinToString("\n")
        logV.text = if (GatewayService.lastLog.isNotEmpty()) "Last event: " + GatewayService.lastLog else ""
    }

    private fun isDefaultDialer() = CallReceiver.isDefaultDialer(this)

    private fun a11yOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.split(':').any { it.startsWith("$packageName/") }
    }

    // ------------------------------------------------------------------ actions

    private fun save() {
        val e = Prefs.p(this).edit()
        e.putString("token", token.text.toString().trim())
        e.putString("chat", chat.text.toString().trim())
        e.putBoolean("enabled", tgOn.isChecked)
        e.putBoolean("gw", gwOn.isChecked)
        e.putString("page", normalizePage(page.text.toString()))
        e.putString("broker", Prefs.BROKERS[broker.selectedItemPosition].first)
        e.putString("bhost", bHost.text.toString().trim())
        e.putString("bport", bPort.text.toString().trim())
        e.putString("bwss", bWss.text.toString().trim())
        e.putString("turl", turnUrl.text.toString().trim())
        e.putString("tuser", turnUser.text.toString().trim())
        e.putString("tpass", turnPass.text.toString().trim())
        e.putInt("src", Prefs.SOURCES[src.selectedItemPosition].first)
        e.putInt("usage", Prefs.USAGES[usage.selectedItemPosition].first)
        e.putBoolean("swaec", swAec.isChecked)
        e.putBoolean("hwaec", hwAec.isChecked)
        e.apply()
        page.setText(normalizePage(page.text.toString()))
        if (gwOn.isChecked) GatewayService.start(this, reload = true)
        else stopService(Intent(this, GatewayService::class.java))
        toast("Saved")
        ui.postDelayed({ refresh() }, 500)
    }

    private fun normalizePage(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return s
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        s = s.substringBefore('#')
        if (!s.endsWith("/") && !s.endsWith(".html")) s += "/"
        return s
    }

    private fun pairingLinkOrNull(): String? {
        save()
        if (!Prefs.pageUrl(this).startsWith("https://")) {
            toast("Enter your iPhone web app address first (it starts with https://).")
            return null
        }
        return buildPairingLink(Prefs.gatewayConfig(this))
    }

    private fun sendPairing() {
        val link = pairingLinkOrNull() ?: return
        if (Prefs.token(this).isBlank() || Prefs.chatId(this).isBlank()) {
            toast("Set up Telegram first, or use Copy pairing link.")
            return
        }
        Thread {
            val r = Telegram.send(
                Prefs.token(this), Prefs.chatId(this),
                "🔗 Your PhoneBridge iPhone link.\n\nOpen it in Safari on your iPhone, then tap Share → Add to Home Screen.\nKeep this link private: it is the key to your phone line.",
                "Open PhoneBridge", link,
            )
            runOnUiThread { toast(if (r.ok) "Sent. Open it on your iPhone." else "Telegram error: ${r.error}") }
        }.start()
    }

    private fun copyPairing() {
        val link = pairingLinkOrNull() ?: return
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("PhoneBridge link", link))
        toast("Copied. Send it to your iPhone privately.")
    }

    private fun testTelegram() {
        save()
        Thread {
            val r = Telegram.send(Prefs.token(this), Prefs.chatId(this), "✅ PhoneBridge is connected. SMS and calls from your Xiaomi will appear here.")
            runOnUiThread { toast(if (r.ok) "Test sent. Check Telegram on your iPhone." else "Telegram error: ${r.error}") }
        }.start()
    }

    private fun requestDialer() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(RoleManager::class.java)
                @Suppress("DEPRECATION")
                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQ_DIALER)
            } else {
                @Suppress("DEPRECATION")
                startActivityForResult(
                    Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                        .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName),
                    REQ_DIALER,
                )
            }
        } catch (e: Exception) {
            launch(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        }
    }

    private fun batterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } else {
            toast("Already unrestricted. On Xiaomi also set Battery saver → No restrictions.")
            launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun miuiAutostart() {
        val i = Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        if (!launch(i, quiet = true)) launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun miuiOtherPermissions() {
        toast("Turn on: Display pop-up windows while running in the background, and Show on Lock screen.")
        val i = Intent("miui.intent.action.APP_PERM_EDITOR")
            .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
            .putExtra("extra_pkgname", packageName)
        if (!launch(i, quiet = true)) launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun launch(i: Intent, quiet: Boolean = false): Boolean = try {
        startActivity(i)
        true
    } catch (e: Exception) {
        if (!quiet) toast("Could not open that screen on this phone.")
        false
    }

    private fun placeLocalCall() {
        val n = dialNum.text.toString().filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
        if (n.isEmpty()) return
        val uri = Uri.fromParts("tel", n, null)
        try {
            if (isDefaultDialer()) getSystemService(TelecomManager::class.java)?.placeCall(uri, Bundle())
            else startActivity(Intent(Intent.ACTION_CALL, uri))
        } catch (e: SecurityException) {
            toast("Allow the phone permission first (step 1).")
        }
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_DIALER = 2
    }
}
