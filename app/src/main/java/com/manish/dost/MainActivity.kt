package com.manish.dost

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.min

/** Jarvis-style HUD: dark navy, glowing cyan rings, central mic core. */
class HudView(context: Context) : View(context) {
    var active = false
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) {
        val size = min(MeasureSpec.getSize(w), 720)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f - 12f
        val cyan = Color.parseColor("#22D3EE")
        val blue = Color.parseColor("#0EA5E9")
        val dim = Color.parseColor("#164E63")

        // Glow halo
        paint.style = Paint.Style.FILL
        paint.color = if (active) Color.argb(70, 34, 211, 238) else Color.argb(35, 14, 165, 233)
        canvas.drawCircle(cx, cy, r * 0.98f, paint)
        paint.color = Color.parseColor("#04121F")
        canvas.drawCircle(cx, cy, r * 0.86f, paint)

        // Concentric rings + arcs
        paint.style = Paint.Style.STROKE
        val rings = listOf(0.86f to 5f, 0.74f to 3f, 0.62f to 6f, 0.50f to 2.5f)
        for ((frac, wdt) in rings) {
            paint.strokeWidth = wdt; paint.color = cyan
            canvas.drawCircle(cx, cy, r * frac, paint)
        }
        paint.strokeWidth = 10f; paint.color = blue; paint.strokeCap = Paint.Cap.ROUND
        val arc = RectF(cx - r * 0.80f, cy - r * 0.80f, cx + r * 0.80f, cy + r * 0.80f)
        canvas.drawArc(arc, -60f, 110f, false, paint)
        canvas.drawArc(arc, 130f, 80f, false, paint)
        paint.strokeWidth = 7f; paint.color = cyan
        val arc2 = RectF(cx - r * 0.56f, cy - r * 0.56f, cx + r * 0.56f, cy + r * 0.56f)
        canvas.drawArc(arc2, 20f, 140f, false, paint)
        canvas.drawArc(arc2, 220f, 90f, false, paint)

        // Tick marks
        paint.strokeWidth = 3f; paint.color = dim
        for (i in 0 until 36) {
            val a = Math.toRadians(i * 10.0)
            val inner = r * 0.88f; val outer = r * (if (i % 3 == 0) 0.96f else 0.92f)
            canvas.drawLine(
                cx + (inner * Math.cos(a)).toFloat(), cy + (inner * Math.sin(a)).toFloat(),
                cx + (outer * Math.cos(a)).toFloat(), cy + (outer * Math.sin(a)).toFloat(), paint)
        }

        // Core
        paint.style = Paint.Style.FILL
        paint.color = if (active) Color.parseColor("#083344") else Color.parseColor("#0B2536")
        canvas.drawCircle(cx, cy, r * 0.42f, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 4f; paint.color = cyan
        canvas.drawCircle(cx, cy, r * 0.42f, paint)

        paint.style = Paint.Style.FILL; paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER; paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = r * 0.30f
        canvas.drawText("🎙", cx, cy + r * 0.02f, paint)
        paint.textSize = r * 0.11f; paint.color = cyan
        canvas.drawText(if (active) "सुन रहा हूँ" else "बंद है", cx, cy + r * 0.24f, paint)
    }
}

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var hud: HudView
    private var running = false
    private var processor: CommandProcessor? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            i?.getStringExtra(AssistantService.EXTRA_STATUS)?.let { statusView.text = it }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bg = Color.parseColor("#020B18")
        val cyan = Color.parseColor("#22D3EE")
        val panel = Color.parseColor("#0A1F33")

        fun panelBg(): GradientDrawable = GradientDrawable().apply {
            setColor(panel); cornerRadius = 28f; setStroke(3, cyan)
        }
        fun label(text: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color); gravity = Gravity.CENTER
            setPadding(24, 14, 24, 14)
        }
        fun hudButton(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text; textSize = 16f; setTextColor(Color.WHITE)
            background = panelBg(); isAllCaps = false
            setPadding(20, 26, 20, 26)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 10) }
            setOnClickListener { action() }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(40, 56, 40, 48)
            gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(bg)
        }

        layout.addView(label("◈ दोस्त  JARVIS ◈", 30f, cyan).apply {
            typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f
        })
        layout.addView(label("दोस्त खुद चालू रहती है — दबाना नहीं पड़ेगा, बस बोलो: Hey दोस्त, काम बोलो", 15f,
            Color.parseColor("#A5F3FC")))

        hud = HudView(this).apply {
            layoutParams = LinearLayout.LayoutParams(680, 680)
            setOnClickListener { if (running) stopAssistant() else startAssistant() }
        }
        layout.addView(hud)

        statusView = label(AssistantService.lastStatus, 18f, Color.parseColor("#E0F2FE")).apply {
            background = panelBg()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 18) }
        }
        layout.addView(statusView)

        // Command chips — tap runs the command directly.
        val chips = GridLayout(this).apply { columnCount = 3 }
        val chipData = listOf(
            "🔦 Flashlight" to "flashlight on करो",
            "🔒 Lock" to "phone lock करो",
            "📞 Call" to "मम्मी को phone लगाओ",
            "💬 WhatsApp" to "whatsapp खोलो",
            "🎵 Music" to "music चलाओ",
            "🕐 समय" to "कितने बजे हैं",
            "🌦 मौसम" to "गिरिडीह का मौसम बताओ",
            "📰 खबर" to "झारखंड की खबर दिखाओ",
            "▶ YouTube" to "youtube खोलो"
        )
        for ((name, cmd) in chipData) {
            chips.addView(Button(this).apply {
                text = name; textSize = 15f; setTextColor(Color.WHITE)
                background = panelBg(); isAllCaps = false
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(6, 6, 6, 6)
                }
                setOnClickListener {
                    if (processor == null) processor = CommandProcessor(this@MainActivity)
                    statusView.text = "▶ $cmd"
                    processor?.handle(cmd)
                }
            })
        }
        layout.addView(chips)


        layout.addView(hudButton("1. Mic, Contacts, Call permission दो") { requestPermissions() })
        layout.addView(hudButton("2. Phone lock के लिए Device Admin चालू करो") { enableDeviceAdmin() })
        layout.addView(hudButton("3. Battery restriction हटाओ (background के लिए)") { requestBatteryExemption() })
        layout.addView(hudButton("4. Back/Home के लिए Accessibility चालू करो") {
            try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            catch (e: Exception) { toast("Settings > Accessibility में दोस्त Assistant चालू करो") }
        })
        // Local profile: whoever uses this phone sets their own name.
        val namePrefs = getSharedPreferences("dost_profile", MODE_PRIVATE)
        val nameField = EditText(this).apply {
            hint = "आपका नाम लिखो (जैसे मनीष)"
            setText(namePrefs.getString("user_name", "") ?: "")
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#67E8F9"))
            background = panelBg(); setPadding(28, 26, 28, 26); textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 0) }
        }
        layout.addView(nameField)
        layout.addView(hudButton("5. नाम save करो (दोस्त इसी नाम से बुलाएगी)") {
            val n = nameField.text.toString().trim()
            if (n.isBlank()) toast("पहले नाम लिखो")
            else {
                namePrefs.edit().putString("user_name", n).apply()
                toast("हो गया! अब दोस्त आपको $n बोलेगी")
            }
        })
        layout.addView(hudButton("6. दोस्त को Default Assistant बनाओ (Settings)") {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS))
            } catch (e: Exception) {
                try {
                    startActivity(Intent(
                        android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
                } catch (e2: Exception) {
                    toast("Settings > Default apps > Digital assistant में दोस्त चुनो")
                }
            }
        })
        layout.addView(hudButton("7. दूसरे app के ऊपर दिखाओ (floating icon)") {
            if (Build.VERSION.SDK_INT >= 23 &&
                !Settings.canDrawOverlays(this)) {
                try {
                    startActivity(Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                    toast("वहाँ दोस्त को allow करो — किनारे पर छोटा glowing icon आएगा")
                } catch (e: Exception) {
                    toast("Settings > Apps > दोस्त > दूसरे app के ऊपर दिखाओ चालू करो")
                }
            } else {
                toast("Floating icon पहले से चालू है")
                startAssistant()
            }
        })

        // v4.4 free AI brain: user's own free Gemini key, phone only.
        layout.addView(label("🧠 मुफ़्त AI दिमाग़ (Gemini) — चाबी सिर्फ़ इसी phone में रहेगी", 16f,
            Color.parseColor("#A5F3FC")))
        val keyField = EditText(this).apply {
            hint = "यहाँ मुफ़्त AI चाबी paste करो"
            setText(namePrefs.getString("gemini_api_key", "") ?: "")
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#67E8F9"))
            background = panelBg(); setPadding(28, 26, 28, 26); textSize = 15f
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 0) }
        }
        layout.addView(keyField)
        layout.addView(hudButton("8. मुफ़्त AI चाबी save करो") {
            val k = keyField.text.toString().trim()
            if (k.length < 10) toast("पहले चाबी paste करो")
            else {
                namePrefs.edit().putString("gemini_api_key", k).apply()
                toast("हो गया! अब दोस्त हर सवाल का जवाब सोचकर देगी")
            }
        })
        layout.addView(hudButton("9. मुफ़्त चाबी लो (Google AI Studio खोलो)") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://aistudio.google.com/apikey")))
                toast("वहाँ Get API key दबाकर चाबी बनाओ, copy करके ऊपर paste करो")
            } catch (e: Exception) { toast("Browser में aistudio.google.com/apikey खोलो") }
        })
        layout.addView(hudButton("▶ दोस्त चालू करो (हमेशा सुनेगा)") { startAssistant() })
        layout.addView(hudButton("⏹ दोस्त बंद करो") { stopAssistant() })
        layout.addView(label("दोस्त Assistant v4.4 • Jarvis HUD • Hey दोस्त बोलो, काम बोलो", 13f, Color.parseColor("#67E8F9")))

        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(layout) })

        // v3.9: auto-start on app open — no circle tap needed, ever.
        // Circle is now only an optional stop/start.
        running = AssistantService.isRunning
        hud.active = running
        if (!running) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) startAssistant()
            else requestPermissions()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Mic granted -> start listening immediately, no tap needed.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED && !AssistantService.isRunning)
            startAssistant()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(AssistantService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(statusReceiver, filter)
        statusView.text = AssistantService.lastStatus
        running = AssistantService.isRunning
        hud.active = running
        // v4.2: every app open/resume re-asserts listening (starting an
        // already-running service is harmless; a stale isRunning flag
        // must never leave दोस्त deaf until a circle tap).
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) startAssistant()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (e: Exception) {}
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun requestPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE, Manifest.permission.SEND_SMS)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), 1)
    }

    private fun enableDeviceAdmin() {
        val admin = ComponentName(this, DostDeviceAdminReceiver::class.java)
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm.isAdminActive(admin)) { toast("Device Admin पहले से चालू है"); return }
        startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "“Hey दोस्त, phone lock करो” command के लिए यह permission चाहिए।")
        })
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Battery restriction पहले से हटी हुई है"); return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun startAssistant() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("पहले mic permission दो"); requestPermissions(); return
        }
        val intent = Intent(this, AssistantService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        running = true; hud.active = true
        statusView.text = "⏳ दोस्त तैयार हो रहा है… फिर Hey दोस्त बोलकर काम बोलिए"
        toast("दोस्त चालू हो रहा है — Hey दोस्त बोलकर काम बोलिए")
    }

    private fun stopAssistant() {
        stopService(Intent(this, AssistantService::class.java))
        running = false; hud.active = false
        statusView.text = "⏹ दोस्त बंद है — app फिर खोलते ही खुद चालू हो जाएगी"
        toast("दोस्त बंद हो गया")
    }
}
