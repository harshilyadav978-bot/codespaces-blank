package com.example.system

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sin

// ───────────────────────── ORB (animated neural sphere) ─────────────────────────
class OrbView(ctx: Context) : View(ctx) {
    var level = 0f      // 0..1 mic loudness
    var mode = 0        // 0 idle, 1 listening, 2 speaking
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var t = 0f

    override fun onDraw(c: Canvas) {
        t += 0.03f
        val cx = width / 2f
        val cy = height / 2f
        val base = minOf(width, height) / 2f
        val col = when (mode) {
            1, 2 -> Color.rgb(255, 70, 70)
            else -> Color.rgb(40, 60, 120)
        }
        p.style = Paint.Style.STROKE
        for (i in 0 until 4) {
            val wob = if (mode != 0) sin(t * 3 + i) * base * 0.03f * (1f + level) else 0f
            val r = base * (0.45f + i * 0.12f) + wob
            p.strokeWidth = 3f
            p.color = col
            p.alpha = 220 - i * 45
            c.drawCircle(cx, cy, r, p)
        }
        p.style = Paint.Style.FILL
        p.color = col
        p.alpha = 90
        c.drawCircle(cx, cy, base * 0.3f * (1f + level * 0.25f), p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 6f
        p.color = col
        p.alpha = 255
        val rect = RectF(cx - base * 0.8f, cy - base * 0.8f, cx + base * 0.8f, cy + base * 0.8f)
        c.drawArc(rect, t * 60f, 70f, false, p)
        c.drawArc(rect, t * 60f + 180f, 40f, false, p)
        postInvalidateOnAnimation()
    }
}

// ───────────────────────── tiny calculator ─────────────────────────
private class Calc(val s: String) {
    var p = 0
    fun parse(): Double {
        val v = expr()
        skip()
        if (p < s.length) throw RuntimeException("bad")
        return v
    }
    private fun skip() { while (p < s.length && s[p] == ' ') p++ }
    private fun expr(): Double {
        var v = term()
        while (true) {
            skip()
            if (p < s.length && s[p] == '+') { p++; v += term() }
            else if (p < s.length && s[p] == '-') { p++; v -= term() }
            else return v
        }
    }
    private fun term(): Double {
        var v = factor()
        while (true) {
            skip()
            if (p < s.length && s[p] == '*') { p++; v *= factor() }
            else if (p < s.length && s[p] == '/') { p++; v /= factor() }
            else return v
        }
    }
    private fun factor(): Double {
        skip()
        if (p < s.length && s[p] == '-') { p++; return -factor() }
        if (p < s.length && s[p] == '(') { p++; val v = expr(); skip(); p++; return v }
        val st = p
        while (p < s.length && (s[p].isDigit() || s[p] == '.')) p++
        return s.substring(st, p).toDouble()
    }
}

// ───────────────────────── MAIN ─────────────────────────
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private lateinit var orb: OrbView
    private lateinit var status: TextView
    private lateinit var net: TextView
    private lateinit var heard: TextView
    private lateinit var reply: TextView
    private var lang = "en-IN"
    private var torchOn = false
    private var voices: List<Voice> = emptyList()
    private var voiceIdx = 0
    private val ui = Handler(Looper.getMainLooper())

    private val jokes = listOf(
        "Why do programmers prefer dark mode? Because light attracts bugs.",
        "I told my phone I needed space. Now it won't stop showing me storage warnings.",
        "There are 10 kinds of people: those who understand binary and those who don't.",
        "My battery and I have something in common. We both die when it matters most."
    )
    private val quotes = listOf(
        "Discipline beats motivation. Show up anyway.",
        "Small steps every day beat big plans someday.",
        "You don't have to be perfect. You have to be consistent.",
        "Hard now, easy later. Easy now, hard later."
    )
    private val facts = listOf(
        "Honey never spoils. Edible honey has been found in ancient Egyptian tombs.",
        "Octopuses have three hearts and blue blood.",
        "A day on Venus is longer than a year on Venus.",
        "Bananas are berries, but strawberries are not."
    )

    private fun tr(en: String, hi: String) = if (lang.startsWith("hi")) hi else en
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun has(l: String, vararg k: String) = k.any { l.contains(it) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs = getSharedPreferences("system", MODE_PRIVATE)
        lang = prefs.getString("lang", "en-IN") ?: "en-IN"
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        buildUi()
        tts = TextToSpeech(this) { s ->
            if (s == TextToSpeech.SUCCESS) {
                ttsReady = true
                setupTts()
                greet()
            }
        }
        netLoop()
    }

    // ───────── UI ─────────
    private val MP = LinearLayout.LayoutParams.MATCH_PARENT
    private val WC = LinearLayout.LayoutParams.WRAP_CONTENT
    private val cBg = Color.rgb(5, 6, 10)
    private val cAcc = Color.rgb(77, 163, 255)
    private val cDim = Color.rgb(95, 112, 137)
    private val cTxt = Color.rgb(215, 227, 244)
    private val cCard = Color.rgb(11, 15, 23)
    private val cLine = Color.rgb(23, 32, 46)

    private lateinit var root: FrameLayout
    private lateinit var dot: View
    private lateinit var menu: LinearLayout
    private lateinit var panel: FrameLayout
    private lateinit var panelTitle: TextView
    private lateinit var panelAction: TextView
    private lateinit var panelBody: LinearLayout
    private lateinit var chatInput: EditText
    private var menuOpen = false
    private var currentPanel = ""
    private var dashClock: TextView? = null
    private var dashDate: TextView? = null

    private fun glow(txt: String, size: Float, color: Int): TextView {
        val v = TextView(this)
        v.text = txt
        v.setTextColor(color)
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        v.letterSpacing = 0.2f
        v.typeface = Typeface.MONOSPACE
        v.setShadowLayer(14f, 0f, 0f, color)
        return v
    }

    private fun buildUi() {
        root = FrameLayout(this)
        root.setBackgroundColor(cBg)

        // ---- HOME ----
        val home = LinearLayout(this)
        home.orientation = LinearLayout.VERTICAL
        home.setPadding(dp(16), dp(36), dp(16), dp(12))

        net = TextView(this)
        net.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        net.typeface = Typeface.MONOSPACE
        net.letterSpacing = 0.15f
        home.addView(net)

        status = TextView(this)
        status.setTextColor(Color.rgb(90, 100, 130))
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        status.gravity = Gravity.CENTER
        status.letterSpacing = 0.2f
        home.addView(status, LinearLayout.LayoutParams(MP, WC))

        orb = OrbView(this)
        orb.setOnClickListener { listen() }
        home.addView(orb, LinearLayout.LayoutParams(MP, 0, 1f))

        heard = TextView(this)
        heard.setTextColor(Color.rgb(110, 120, 150))
        heard.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        heard.gravity = Gravity.CENTER
        home.addView(heard, LinearLayout.LayoutParams(MP, WC))

        reply = TextView(this)
        reply.setTextColor(cTxt)
        reply.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        reply.gravity = Gravity.CENTER
        reply.setPadding(dp(8), dp(8), dp(8), dp(8))
        val sv = ScrollView(this)
        sv.addView(reply)
        home.addView(sv, LinearLayout.LayoutParams(MP, dp(110)))

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        val barBg = GradientDrawable()
        barBg.setColor(cCard)
        barBg.setStroke(dp(1), cLine)
        barBg.cornerRadius = dp(26).toFloat()
        bar.background = barBg
        bar.setPadding(dp(18), 0, dp(6), 0)

        chatInput = EditText(this)
        chatInput.hint = "Type a command"
        chatInput.setHintTextColor(cDim)
        chatInput.setTextColor(cTxt)
        chatInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        chatInput.background = null
        chatInput.setSingleLine(true)
        chatInput.imeOptions = EditorInfo.IME_ACTION_SEND
        chatInput.setOnEditorActionListener { _, _, _ -> sendChat(); true }
        bar.addView(chatInput, LinearLayout.LayoutParams(0, dp(52), 1f))

        val mic = glow("◉", 22f, cAcc)
        mic.setPadding(dp(12), dp(8), dp(12), dp(8))
        mic.setOnClickListener { listen() }
        bar.addView(mic)
        val send = glow("➤", 18f, cAcc)
        send.setPadding(dp(8), dp(8), dp(14), dp(8))
        send.setOnClickListener { sendChat() }
        bar.addView(send)

        val blp = LinearLayout.LayoutParams(MP, WC)
        blp.setMargins(0, dp(8), 0, 0)
        home.addView(bar, blp)
        root.addView(home, FrameLayout.LayoutParams(MP, MP))

        // ---- DOT (top right) ----
        val hit = FrameLayout(this)
        val inner = View(this)
        val dbg = GradientDrawable()
        dbg.shape = GradientDrawable.OVAL
        dbg.setColor(cAcc)
        dbg.setStroke(dp(3), Color.argb(90, 77, 163, 255))
        inner.background = dbg
        hit.addView(inner, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        dot = inner
        hit.setOnClickListener { toggleMenu() }
        val hlp = FrameLayout.LayoutParams(dp(52), dp(52))
        hlp.gravity = Gravity.TOP or Gravity.END
        hlp.setMargins(0, dp(22), dp(6), 0)
        root.addView(hit, hlp)

        // ---- MENU (appears under the dot) ----
        menu = LinearLayout(this)
        menu.orientation = LinearLayout.VERTICAL
        menu.gravity = Gravity.END
        val mbg = GradientDrawable()
        mbg.setColor(Color.argb(240, 5, 6, 10))
        mbg.setStroke(dp(1), cLine)
        mbg.cornerRadius = dp(16).toFloat()
        menu.background = mbg
        menu.setPadding(dp(6), dp(4), dp(6), dp(4))
        menu.visibility = View.GONE
        for (n in listOf("CONTROL", "DASHBOARD", "MEMORY", "SETTINGS")) {
            val tv = glow(n, 14f, cTxt)
            tv.setPadding(dp(18), dp(13), dp(12), dp(13))
            tv.setOnClickListener { toggleMenu(); openPanel(n) }
            menu.addView(tv)
        }
        val mlp = FrameLayout.LayoutParams(WC, WC)
        mlp.gravity = Gravity.TOP or Gravity.END
        mlp.setMargins(0, dp(76), dp(12), 0)
        root.addView(menu, mlp)

        // ---- PANEL (opens over home) ----
        panel = FrameLayout(this)
        panel.setBackgroundColor(cBg)
        panel.visibility = View.GONE
        val pc = LinearLayout(this)
        pc.orientation = LinearLayout.VERTICAL
        pc.setPadding(dp(16), dp(36), dp(16), dp(12))
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        panelTitle = glow("", 13f, cAcc)
        head.addView(panelTitle, LinearLayout.LayoutParams(0, WC, 1f))
        panelAction = glow("", 12f, cAcc)
        panelAction.setPadding(dp(10), dp(8), dp(14), dp(8))
        head.addView(panelAction)
        val close = glow("✕", 18f, cDim)
        close.setPadding(dp(10), dp(8), dp(4), dp(8))
        close.setOnClickListener { closePanel() }
        head.addView(close)
        pc.addView(head)
        val psv = ScrollView(this)
        panelBody = LinearLayout(this)
        panelBody.orientation = LinearLayout.VERTICAL
        psv.addView(panelBody)
        pc.addView(psv, LinearLayout.LayoutParams(MP, 0, 1f))
        panel.addView(pc, FrameLayout.LayoutParams(MP, MP))
        root.addView(panel, FrameLayout.LayoutParams(MP, MP))

        setContentView(root)
        setStatus("STANDING BY")
    }

    private fun setStatus(s: String) { status.text = s }

    private fun sendChat() {
        val t = chatInput.text.toString().trim()
        if (t.isEmpty()) return
        chatInput.setText("")
        handle(t)
    }

    private fun toggleMenu() {
        menuOpen = !menuOpen
        if (menuOpen) {
            menu.alpha = 0f
            menu.translationY = -dp(10).toFloat()
            menu.visibility = View.VISIBLE
            menu.animate().alpha(1f).translationY(0f).setDuration(220).start()
            for (i in 0 until menu.childCount) {
                val c = menu.getChildAt(i)
                c.alpha = 0f
                c.translationX = dp(12).toFloat()
                c.animate().alpha(1f).translationX(0f).setStartDelay(60L * (i + 1)).setDuration(200).start()
            }
            dot.animate().scaleX(1.25f).scaleY(1.25f).setDuration(200).start()
        } else {
            menu.animate().alpha(0f).translationY(-dp(10).toFloat()).setDuration(160)
                .withEndAction { menu.visibility = View.GONE }.start()
            dot.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
    }

    private fun openPanel(name: String) {
        currentPanel = name
        panelTitle.text = name
        panelAction.text = ""
        panelAction.setOnClickListener(null)
        panelBody.removeAllViews()
        when (name) {
            "DASHBOARD" -> buildDashboard()
            "CONTROL" -> buildControl()
            "MEMORY" -> buildMemory()
            "SETTINGS" -> buildSettings()
        }
        panel.animate().cancel()
        panel.alpha = 0f
        panel.translationY = dp(24).toFloat()
        panel.visibility = View.VISIBLE
        panel.animate().alpha(1f).translationY(0f).setDuration(240).start()
    }

    private fun closePanel() {
        currentPanel = ""
        panel.animate().alpha(0f).translationY(dp(24).toFloat()).setDuration(180)
            .withEndAction { panel.visibility = View.GONE }.start()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (menuOpen) toggleMenu()
        else if (currentPanel != "") closePanel()
        else super.onBackPressed()
    }

    // ───────── panel helpers ─────────
    private fun card(label: String): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val bg = GradientDrawable()
        bg.setColor(cCard)
        bg.setStroke(dp(1), cLine)
        bg.cornerRadius = dp(14).toFloat()
        c.background = bg
        c.setPadding(dp(14), dp(12), dp(14), dp(12))
        val l = TextView(this)
        l.text = label
        l.setTextColor(cDim)
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
        l.letterSpacing = 0.25f
        l.typeface = Typeface.MONOSPACE
        c.addView(l)
        val lp = LinearLayout.LayoutParams(MP, WC)
        lp.setMargins(0, dp(10), 0, 0)
        panelBody.addView(c, lp)
        return c
    }

    private fun line(c: LinearLayout, text: String, color: Int = cTxt, size: Float = 14f): TextView {
        val t = TextView(this)
        t.text = text
        t.setTextColor(color)
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        t.typeface = Typeface.MONOSPACE
        t.setPadding(0, dp(6), 0, dp(2))
        c.addView(t)
        return t
    }

    private fun act(c: LinearLayout, label: String, cmd: String) {
        val t = glow(label, 14f, cTxt)
        t.setPadding(0, dp(12), 0, dp(12))
        t.setOnClickListener { handle(cmd) }
        c.addView(t)
    }

    // ───────── DASHBOARD (real phone data) ─────────
    private val dashTick = object : Runnable {
        override fun run() {
            if (currentPanel != "DASHBOARD") return
            val n = java.util.Date()
            dashClock?.text = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(n)
            dashDate?.text = java.text.SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(n)
            ui.postDelayed(this, 1000)
        }
    }

    private fun netName(): String {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return "OFFLINE"
        val n = cm.activeNetwork ?: return "OFFLINE"
        val c = cm.getNetworkCapabilities(n) ?: return "OFFLINE"
        return if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) "WI-FI · ONLINE"
        else if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) "MOBILE DATA · ONLINE"
        else "ONLINE"
    }

    private fun buildDashboard() {
        panelAction.text = "MAP ›"
        panelAction.setOnClickListener { go(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))) }

        val c1 = card("NOW")
        dashClock = line(c1, "", cTxt, 44f)
        dashClock?.setShadowLayer(16f, 0f, 0f, cAcc)
        dashDate = line(c1, "", cDim, 13f)
        val al = (getSystemService(Context.ALARM_SERVICE) as AlarmManager).nextAlarmClock
        line(c1, if (al != null) "Next alarm  " + java.text.SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(java.util.Date(al.triggerTime)) else "No alarm set", cDim, 12f)
        ui.removeCallbacks(dashTick)
        ui.post(dashTick)

        val c2 = card("PHONE")
        val rr = LinearLayout(this)
        rr.orientation = LinearLayout.HORIZONTAL
        fun ring(p: Int, ctr: String, lb: String, col: Int) {
            rr.addView(RingView(this, p, ctr, lb, col), LinearLayout.LayoutParams(0, dp(112), 1f))
        }
        val bat = batteryPct()
        val sf = StatFs(Environment.getDataDirectory().path)
        val stUsed = ((sf.totalBytes - sf.availableBytes) * 100 / sf.totalBytes).toInt()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val ramUsed = ((mi.totalMem - mi.availMem) * 100 / mi.totalMem).toInt()
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10
        ring(bat.coerceAtLeast(0), "$bat%", "BATTERY", if (bat in 0..19) Color.rgb(255, 93, 93) else Color.rgb(55, 214, 122))
        ring(stUsed, "$stUsed%", "STORAGE", cAcc)
        ring(ramUsed, "$ramUsed%", "RAM", cAcc)
        ring(temp * 100 / 60, "$temp°", "TEMP", Color.rgb(255, 184, 77))
        c2.addView(rr)

        val c3 = card("NETWORK")
        line(c3, netName(), cTxt, 16f)
        line(c3, "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}", cDim, 12f)
        line(c3, "Uptime  ${SystemClock.elapsedRealtime() / 3600000} h", cDim, 12f)

        val tk = tasks().lines().filter { it.isNotBlank() }
        val c4 = card("TASKS · ${tk.size}")
        if (tk.isEmpty()) line(c4, "—", cDim) else tk.take(4).forEach { line(c4, it, cTxt, 13f) }

        val nt = notes().lines().filter { it.isNotBlank() }
        val c5 = card("LATEST NOTES")
        if (nt.isEmpty()) line(c5, "—", cDim) else nt.takeLast(3).reversed().forEach { line(c5, it, cTxt, 13f) }
    }

    // ───────── CONTROL ─────────
    private fun buildControl() {
        val c1 = card("PHONE")
        act(c1, "TORCH ON", "torch on")
        act(c1, "TORCH OFF", "torch off")
        act(c1, "VOLUME UP", "volume up")
        act(c1, "VOLUME DOWN", "volume down")
        act(c1, "MUTE", "volume mute")
        val c2 = card("OPEN")
        act(c2, "CAMERA", "camera")
        act(c2, "DIALER", "call")
        act(c2, "WI-FI", "wifi")
        act(c2, "BLUETOOTH", "bluetooth")
        act(c2, "AIRPLANE MODE", "airplane")
        act(c2, "DISPLAY", "display settings")
        act(c2, "ALL SETTINGS", "settings")
    }

    // ───────── MEMORY ─────────
    private fun buildMemory() {
        panelBody.removeAllViews()
        val n = notes().lines().filter { it.isNotBlank() }
        val c1 = card("NOTES · ${n.size}")
        if (n.isEmpty()) line(c1, "—", cDim) else n.reversed().forEach { line(c1, it, cTxt, 14f) }
        val clr1 = glow("CLEAR NOTES", 12f, cDim)
        clr1.setPadding(0, dp(14), 0, dp(4))
        clr1.setOnClickListener { prefs.edit().remove("notes").apply(); buildMemory() }
        c1.addView(clr1)

        val t = tasks().lines().filter { it.isNotBlank() }
        val c2 = card("TASKS · ${t.size}")
        if (t.isEmpty()) line(c2, "—", cDim) else t.forEach { line(c2, it, cTxt, 14f) }
        val clr2 = glow("CLEAR TASKS", 12f, cDim)
        clr2.setPadding(0, dp(14), 0, dp(4))
        clr2.setOnClickListener { prefs.edit().remove("tasks").apply(); buildMemory() }
        c2.addView(clr2)
    }

    // ───────── SETTINGS ─────────
    private fun buildSettings() {
        val c = card("VOICE")
        val lt = glow("", 14f, cTxt)
        lt.setPadding(0, dp(12), 0, dp(12))
        val vt = glow("", 14f, cTxt)
        vt.setPadding(0, dp(12), 0, dp(12))
        fun upL() { lt.text = "LANGUAGE   " + (if (lang.startsWith("hi")) "हिंदी" else "English") }
        fun upV() { vt.text = "VOICE   " + (if (voices.isEmpty()) "default" else "${voiceIdx + 1} / ${voices.size}") }
        upL()
        upV()
        lt.setOnClickListener { toggleLang(); upL(); upV() }
        vt.setOnClickListener { cycleVoice(); upV() }
        c.addView(lt)
        c.addView(vt)
    }

    private fun online(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        val c = cm.getNetworkCapabilities(n) ?: return false
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun netLoop() {
        val on = online()
        net.text = if (on) "ONLINE · FULL POWER" else "OFFLINE · CORE"
        net.setTextColor(if (on) Color.rgb(90, 200, 140) else Color.rgb(200, 120, 90))
        ui.postDelayed({ netLoop() }, 3000)
    }

    // ───────── voice out ─────────
    private fun setupTts() {
        val t = tts ?: return
        t.language = Locale.forLanguageTag(lang)
        val code = lang.substring(0, 2)
        voices = (t.voices ?: emptySet<Voice>())
            .filter { it.locale.language == code }
            .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
        if (voices.isNotEmpty()) {
            val saved = prefs.getString("voice_$code", null)
            val idx = voices.indexOfFirst { it.name == saved }
            voiceIdx = if (idx >= 0) idx else {
                val f = voices.indexOfFirst { it.name.contains("female", true) || it.name.contains("-f-") }
                if (f >= 0) f else 0
            }
            t.voice = voices[voiceIdx]
        }
        t.setPitch(1.05f)
        t.setSpeechRate(0.95f)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { ui.post { orb.mode = 2; setStatus("SPEAKING") } }
            override fun onDone(id: String?) { ui.post { orb.mode = 0; setStatus("STANDING BY") } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { ui.post { orb.mode = 0; setStatus("STANDING BY") } }
        })
    }

    private fun cycleVoice() {
        val t = tts ?: return
        if (voices.isEmpty()) { say(tr("No other voices found for this language.", "इस भाषा की और आवाज़ें नहीं मिलीं.")); return }
        voiceIdx = (voiceIdx + 1) % voices.size
        t.voice = voices[voiceIdx]
        prefs.edit().putString("voice_" + lang.substring(0, 2), voices[voiceIdx].name).apply()
        say(tr("Voice ${voiceIdx + 1} of ${voices.size}. How is this one?", "आवाज़ ${voiceIdx + 1} में से ${voices.size}. यह कैसी है?"))
    }

    private fun toggleLang() {
        lang = if (lang.startsWith("hi")) "en-IN" else "hi-IN"
        prefs.edit().putString("lang", lang).apply()
        setupTts()
        say(tr("English mode.", "हिंदी मोड चालू."))
    }

    private fun say(text: String) {
        reply.text = text
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    private fun greet() {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val g = if (h < 12) tr("Good morning", "सुप्रभात") else if (h < 17) tr("Good afternoon", "नमस्ते") else tr("Good evening", "शुभ संध्या")
        var msg = "$g. " + tr("System online. Tap talk and give me a command.", "सिस्टम चालू है. टॉक दबाओ और आदेश दो.")
        val pct = batteryPct()
        if (pct in 0..19) msg += " " + tr("Battery is low at $pct percent.", "बैटरी कम है, $pct प्रतिशत.")
        say(msg)
    }

    // ───────── voice in ─────────
    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            say(tr("Speech recognition is not available on this phone.", "इस फ़ोन पर आवाज़ पहचान उपलब्ध नहीं है."))
            return
        }
        tts?.stop()
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { orb.mode = 1; setStatus("LISTENING") }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rms: Float) { orb.level = ((rms + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { orb.mode = 0; orb.level = 0f; setStatus("THINKING") }
            override fun onError(e: Int) {
                orb.mode = 0; orb.level = 0f; setStatus("STANDING BY")
                if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    say(tr("I didn't catch that.", "मैंने सुना नहीं."))
                else
                    say(tr("Voice error $e. Check internet or the speech language pack.", "आवाज़ में दिक्कत $e. इंटरनेट या भाषा पैक जाँचो."))
            }
            override fun onResults(res: Bundle?) {
                val t = res?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (t.isNullOrBlank()) { say(tr("I didn't catch that.", "मैंने सुना नहीं.")); return }
                handle(t)
            }
            override fun onPartialResults(p: Bundle?) {
                val t = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!t.isNullOrBlank()) heard.text = t
            }
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, !online())
        r.startListening(i)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 1 && res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) listen()
        else say(tr("I need microphone permission to hear you.", "सुनने के लिए माइक की अनुमति चाहिए."))
    }

    // ───────── helpers ─────────
    private fun go(i: Intent): Boolean = try { startActivity(i); true } catch (e: ActivityNotFoundException) {
        say(tr("I can't do that on this phone.", "यह इस फ़ोन पर नहीं हो पा रहा.")); false
    }

    private fun url(u: String) = go(Intent(Intent.ACTION_VIEW, Uri.parse(u)))

    private fun batteryPct(): Int {
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val lv = bi.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val sc = bi.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (lv < 0) -1 else lv * 100 / sc
    }

    private fun charging(): Boolean {
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        val s = bi.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun openApp(name: String): Boolean {
        val pm = packageManager
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val map = mapOf("व्हाट्सएप" to "whatsapp", "यूट्यूब" to "youtube", "कैमरा" to "camera", "इंस्टाग्राम" to "instagram",
            "गूगल" to "google", "क्रोम" to "chrome", "सेटिंग" to "settings", "फोन" to "phone", "गैलरी" to "gallery")
        val n = (map[name.trim()] ?: name.trim()).removeSuffix(" app").trim()
        val hit = pm.queryIntentActivities(q, 0).firstOrNull { it.loadLabel(pm).toString().lowercase().contains(n) } ?: return false
        val launch = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return false
        startActivity(launch)
        return true
    }

    private fun tryCalc(l: String): String? {
        val e = l.replace("what is", "").replace("what's", "").replace("calculate", "").replace("kitna hota hai", "")
            .replace("plus", "+").replace("minus", "-").replace("multiplied by", "*").replace("times", "*")
            .replace("into", "*").replace("divided by", "/").replace("×", "*").replace("÷", "/").replace(" x ", "*")
            .replace("?", "").trim()
        if (!e.any { it.isDigit() } || !e.any { it in "+-*/" } || !Regex("^[0-9+\\-*/(). ]+$").matches(e)) return null
        return try {
            val v = Calc(e).parse()
            if (v == floor(v) && abs(v) < 1e15) v.toLong().toString() else String.format(Locale.US, "%.4f", v)
        } catch (x: Exception) { null }
    }

    private fun notes() = prefs.getString("notes", "") ?: ""
    private fun tasks() = prefs.getString("tasks", "") ?: ""

    private fun showNotes() {
        val n = notes()
        AlertDialog.Builder(this).setTitle("Notes").setMessage(if (n.isBlank()) "—" else n)
            .setPositiveButton("OK", null).setNegativeButton("Clear") { _, _ -> prefs.edit().remove("notes").apply() }.show()
    }

    private fun showTasks() {
        val n = tasks()
        AlertDialog.Builder(this).setTitle("Tasks").setMessage(if (n.isBlank()) "—" else n)
            .setPositiveButton("OK", null).setNegativeButton("Clear") { _, _ -> prefs.edit().remove("tasks").apply() }.show()
    }

    // ───────── COMMAND BRAIN ─────────
    private fun handle(raw: String) {
        heard.text = raw
        val l = raw.lowercase().trim()
        setStatus("STANDING BY")

        // stop
        if (has(l, "stop talking", "chup", "चुप", "be quiet")) { tts?.stop(); return }

        // language
        if (has(l, "speak hindi", "hindi mode", "hindi bolo", "हिंदी में बोलो")) { lang = "hi-IN"; prefs.edit().putString("lang", lang).apply(); setupTts(); say("हिंदी मोड चालू."); return }
        if (has(l, "speak english", "english mode", "english bolo", "अंग्रेजी में बोलो")) { lang = "en-IN"; prefs.edit().putString("lang", lang).apply(); setupTts(); say("English mode."); return }

        // calculator
        tryCalc(l)?.let { say(tr("That is $it.", "जवाब है $it.")); return }

        // time / date
        if (has(l, "what time", "the time", "time is it", "samay", "kitne baje", "कितने बजे", "समय", "टाइम क्या")) {
            val c = Calendar.getInstance()
            val h = c.get(Calendar.HOUR); val m = c.get(Calendar.MINUTE)
            val ap = if (c.get(Calendar.AM_PM) == Calendar.AM) "AM" else "PM"
            say(tr("It is ${if (h == 0) 12 else h}:${"%02d".format(m)} $ap.", "अभी ${if (h == 0) 12 else h} बजकर $m मिनट हुए हैं."))
            return
        }
        if (has(l, "today's date", "what date", "which day", "what day", "tarikh", "तारीख", "आज कौन सा दिन", "aaj kya din")) {
            val d = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.forLanguageTag(lang)).format(java.util.Date())
            say(tr("Today is $d.", "आज $d है.")); return
        }

        // battery / device
        if (has(l, "battery", "बैटरी", "charge kitna")) {
            val p = batteryPct()
            say(tr("Battery is at $p percent${if (charging()) " and charging" else ""}.", "बैटरी $p प्रतिशत है${if (charging()) " और चार्ज हो रही है" else ""}."))
            return
        }
        if (has(l, "device info", "phone info", "mera phone", "my phone", "फोन की जानकारी")) {
            say("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}."); return
        }

        // flashlight
        if (has(l, "torch", "flashlight", "flash light", "टॉर्च", "टार्च")) {
            val off = has(l, "off", "band", "बंद")
            try {
                val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                cm.setTorchMode(cm.cameraIdList[0], !off)
                torchOn = !off
                say(if (torchOn) tr("Torch on.", "टॉर्च चालू.") else tr("Torch off.", "टॉर्च बंद."))
            } catch (e: Exception) { say(tr("Torch is not available.", "टॉर्च उपलब्ध नहीं है.")) }
            return
        }

        // volume
        if (has(l, "volume", "awaz", "आवाज़", "आवाज")) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when {
                has(l, "up", "increase", "badhao", "बढ़ा", "बढा", "zyada") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                has(l, "down", "decrease", "kam", "कम", "ghata") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                has(l, "mute", "zero", "band", "बंद") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                has(l, "max", "full", "फुल") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
                else -> { say(tr("Say volume up, down, mute or max.", "बोलो वॉल्यूम बढ़ाओ, कम करो, म्यूट या फुल.")); return }
            }
            say(tr("Done.", "हो गया.")); return
        }

        // timer
        if (has(l, "timer", "टाइमर")) {
            val m = Regex("(\\d+)\\s*(hour|ghant|घंट|minute|min|मिनट|second|sec|सेकंड)").find(l)
            if (m != null) {
                val n = m.groupValues[1].toInt()
                val u = m.groupValues[2]
                val secs = if (u.startsWith("hour") || u.startsWith("ghant") || u.startsWith("घंट")) n * 3600 else if (u.startsWith("sec") || u.startsWith("सेकंड")) n else n * 60
                if (go(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, secs).putExtra(AlarmClock.EXTRA_SKIP_UI, true)))
                    say(tr("Timer set for $n ${m.groupValues[2]}.", "$n ${m.groupValues[2]} का टाइमर लग गया."))
            } else say(tr("For how long? Say, timer 10 minutes.", "कितनी देर का? बोलो, टाइमर 10 मिनट."))
            return
        }

        // alarm
        if (has(l, "alarm", "अलार्म", "jaga", "जगा")) {
            val m = Regex("(\\d{1,2})(?:[: .](\\d{2}))?\\s*(am|pm|a\\.m|p\\.m|baje|बजे|subah|सुबह|shaam|शाम|raat|रात)?").find(l)
            if (m != null) {
                var h = m.groupValues[1].toInt()
                val mi = m.groupValues[2].toIntOrNull() ?: 0
                val mer = m.groupValues[3]
                val pm = mer.startsWith("p") || mer == "shaam" || mer == "शाम" || mer == "raat" || mer == "रात"
                if (pm && h < 12) h += 12
                if ((mer.startsWith("a") || mer == "subah" || mer == "सुबह") && h == 12) h = 0
                if (h in 0..23 && mi in 0..59) {
                    if (go(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, mi)
                            .putExtra(AlarmClock.EXTRA_MESSAGE, "System").putExtra(AlarmClock.EXTRA_SKIP_UI, true)))
                        say(tr("Alarm set for ${"%02d".format(h)}:${"%02d".format(mi)}.", "अलार्म ${"%02d".format(h)}:${"%02d".format(mi)} पर लग गया."))
                    return
                }
            }
            say(tr("What time? Say, set alarm 6:30 am.", "किस समय? बोलो, अलार्म 6:30 am."))
            return
        }

        // notes & tasks
        Regex("(?:add note|take a note|note that|note|yaad rakh|नोट करो|नोट)\\s+(.+)").find(l)?.let {
            if (!has(l, "notes")) {
                prefs.edit().putString("notes", (notes() + "\n• " + it.groupValues[1]).trim()).apply()
                say(tr("Noted.", "नोट कर लिया.")); return
            }
        }
        if (has(l, "read notes", "my notes", "show notes", "नोट्स दिखाओ", "mere notes")) {
            val n = notes(); say(if (n.isBlank()) tr("No notes yet.", "अभी कोई नोट नहीं.") else n); return
        }
        if (has(l, "clear notes", "delete notes", "नोट्स मिटाओ")) { prefs.edit().remove("notes").apply(); say(tr("Notes cleared.", "नोट्स मिट गए.")); return }
        Regex("(?:add task|new task|task add|task|kaam add|काम जोड़ो|remind me to)\\s+(.+)").find(l)?.let {
            if (!has(l, "tasks")) {
                prefs.edit().putString("tasks", (tasks() + "\n☐ " + it.groupValues[1]).trim()).apply()
                say(tr("Task added.", "काम जुड़ गया.")); return
            }
        }
        if (has(l, "my tasks", "list tasks", "show tasks", "mere kaam", "मेरे काम")) {
            val n = tasks(); say(if (n.isBlank()) tr("No tasks.", "कोई काम नहीं.") else n); return
        }
        if (has(l, "clear tasks", "delete tasks")) { prefs.edit().remove("tasks").apply(); say(tr("Tasks cleared.", "काम मिट गए.")); return }

        // calls / messages
        if (has(l, "call", "dial", "phone lagao", "कॉल")) {
            val digits = l.filter { it.isDigit() }
            if (digits.length >= 3) { go(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits"))); say(tr("Opening the dialer.", "डायलर खोल रही हूँ.")) }
            else { go(Intent(Intent.ACTION_DIAL)); say(tr("Opening the dialer. Pick the contact.", "डायलर खुल गया, कॉन्टैक्ट चुनो.")) }
            return
        }
        if (has(l, "send sms", "send a text", "text message", "message bhej", "मैसेज भेज")) {
            go(Intent(Intent.ACTION_VIEW, Uri.parse("sms:"))); return
        }

        // media / web
        Regex("(?:play|chalao|bajao|chala do|गाना चलाओ|चलाओ|बजाओ)\\s+(.+)").find(l)?.let {
            url("https://www.youtube.com/results?search_query=" + Uri.encode(it.groupValues[1]))
            say(tr("Searching YouTube for ${it.groupValues[1]}.", "यूट्यूब पर ${it.groupValues[1]} ढूँढ रही हूँ.")); return
        }
        Regex("(?:navigate to|directions to|take me to|rasta|route to|रास्ता)\\s+(.+)").find(l)?.let {
            url("google.navigation:q=" + Uri.encode(it.groupValues[1])); return
        }
        if (has(l, "weather", "mausam", "मौसम")) { url("https://www.google.com/search?q=" + Uri.encode("weather")); return }
        if (has(l, "news", "khabar", "समाचार", "ख़बर", "खबर")) { url("https://news.google.com"); return }
        if (has(l, "camera", "selfie", "photo", "कैमरा")) { go(Intent(MediaStore.ACTION_IMAGE_CAPTURE)); return }
        Regex("(?:search for|search|google|khojo|ढूँढो|खोजो)\\s+(.+)").find(l)?.let {
            url("https://www.google.com/search?q=" + Uri.encode(it.groupValues[1])); say(tr("Searching.", "खोज रही हूँ.")); return
        }

        // settings
        if (has(l, "wifi", "wi-fi", "वाईफाई")) { go(Intent(Settings.ACTION_WIFI_SETTINGS)); return }
        if (has(l, "bluetooth", "ब्लूटूथ")) { go(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return }
        if (has(l, "airplane", "flight mode", "एयरप्लेन")) { go(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)); return }
        if (has(l, "display settings", "brightness", "ब्राइटनेस")) { go(Intent(Settings.ACTION_DISPLAY_SETTINGS)); return }
        if (has(l, "settings", "सेटिंग")) { go(Intent(Settings.ACTION_SETTINGS)); return }

        // fun
        if (has(l, "joke", "chutkula", "चुटकुला")) { say(jokes.random()); return }
        if (has(l, "motivat", "inspire", "प्रेरणा", "motivation")) { say(quotes.random()); return }
        if (has(l, "fun fact", "trivia", "fact", "रोचक")) { say(facts.random()); return }
        if (has(l, "flip a coin", "toss a coin", "coin", "सिक्का")) { say(if ((0..1).random() == 0) tr("Heads.", "चित.") else tr("Tails.", "पट.")); return }
        if (has(l, "roll a dice", "roll a die", "dice", "पासा")) { say(tr("You rolled a ${(1..6).random()}.", "पासा आया ${(1..6).random()}.")); return }

        // identity / greetings
        if (has(l, "who are you", "your name", "tum kaun", "तुम कौन", "आपका नाम")) { say(tr("I am System, your personal assistant.", "मैं सिस्टम हूँ, तुम्हारी निजी असिस्टेंट.")); return }
        if (has(l, "hello", "hi system", "hey", "namaste", "नमस्ते", "हेलो")) { greet(); return }
        if (has(l, "thank", "shukriya", "धन्यवाद", "शुक्रिया")) { say(tr("Anytime.", "कभी भी.")); return }

        // open app (last, so other words win first)
        val m1 = Regex("(?:open|launch|start|kholo|khol do|khol|खोलो|खोल दो|खोल)\\s+(.+)").find(l)
        val m2 = Regex("(.+?)\\s+(?:kholo|khol do|khol|खोलो|खोल दो|खोल|open karo|chalu karo)").find(l)
        val target = (m1?.groupValues?.get(1) ?: m2?.groupValues?.get(1))
        if (target != null) {
            if (openApp(target)) say(tr("Opening $target.", "$target खोल रही हूँ."))
            else say(tr("I couldn't find an app called $target.", "$target नाम का ऐप नहीं मिला."))
            return
        }

        // fallback
        if (online()) {
            url("https://www.google.com/search?q=" + Uri.encode(raw))
            say(tr("I don't know that yet. Searching Google for you.", "यह मुझे अभी नहीं आता. गूगल पर खोज रही हूँ."))
        } else {
            say(tr("I don't know that yet, and I'm offline.", "यह मुझे अभी नहीं आता, और मैं ऑफ़लाइन हूँ."))
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }
}

// ───────────────────────── RING (dashboard gauge) ─────────────────────────
class RingView(ctx: Context, private val pct: Int, private val center: String, private val label: String, private val col: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = minOf(w, h * 0.78f) / 2f - 6f
        val cx = w / 2f
        val cy = r + 8f
        p.style = Paint.Style.STROKE
        p.strokeWidth = 8f
        p.strokeCap = Paint.Cap.ROUND
        p.color = Color.rgb(23, 32, 46)
        c.drawCircle(cx, cy, r, p)
        p.color = col
        c.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -90f, 360f * pct.coerceIn(0, 100) / 100f, false, p)
        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.color = Color.rgb(215, 227, 244)
        p.textSize = r * 0.5f
        c.drawText(center, cx, cy + r * 0.18f, p)
        p.color = Color.rgb(95, 112, 137)
        p.textSize = r * 0.3f
        c.drawText(label, cx, cy + r + r * 0.55f, p)
    }
}
