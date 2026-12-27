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
import android.media.AudioManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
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
    // v5.3 state colours: blue wait / green listening / orange speaking / grey off
    var stateColor: Int = Color.parseColor("#1D4ED8")
        set(v) { field = v; invalidate() }
    var stateText: String = "Hey Jarvis बोलो"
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
        val cyan = stateColor
        val blue = stateColor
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

        // Robot head (Manish's design): helmet, glowing eyes, jaw lines.
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 5f; paint.color = cyan
        val head = RectF(cx - r*0.26f, cy - r*0.34f, cx + r*0.26f, cy + r*0.30f)
        canvas.drawRoundRect(head, r*0.18f, r*0.18f, paint)
        paint.strokeWidth = 3f
        canvas.drawArc(RectF(cx-r*0.34f, cy-r*0.42f, cx+r*0.34f, cy+r*0.30f), 180f, 180f, false, paint)
        // ears
        paint.style = Paint.Style.FILL; paint.color = blue
        canvas.drawRoundRect(RectF(cx-r*0.34f, cy-r*0.10f, cx-r*0.26f, cy+r*0.10f), 8f, 8f, paint)
        canvas.drawRoundRect(RectF(cx+r*0.26f, cy-r*0.10f, cx+r*0.34f, cy+r*0.10f), 8f, 8f, paint)
        // glowing eyes
        paint.color = if (active) Color.parseColor("#A5F3FC") else cyan
        canvas.drawRoundRect(RectF(cx-r*0.19f, cy-r*0.10f, cx-r*0.05f, cy-r*0.03f), 10f, 10f, paint)
        canvas.drawRoundRect(RectF(cx+r*0.05f, cy-r*0.10f, cx+r*0.19f, cy-r*0.03f), 10f, 10f, paint)
        // nose + mouth lines
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f; paint.color = cyan
        canvas.drawLine(cx, cy-r*0.02f, cx-r*0.03f, cy+r*0.10f, paint)
        canvas.drawLine(cx-r*0.10f, cy+r*0.18f, cx+r*0.10f, cy+r*0.18f, paint)
        canvas.drawLine(cx-r*0.07f, cy+r*0.24f, cx+r*0.07f, cy+r*0.24f, paint)
        paint.style = Paint.Style.FILL; paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER; paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = r * 0.11f; paint.color = cyan
        canvas.drawText(stateText, cx, cy + r*0.40f, paint)
    }
}

class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var alwaysOnView: TextView
    private lateinit var micView: TextView
    private lateinit var heardView: TextView
    private var tapRecognizer: SpeechRecognizer? = null
    private lateinit var hud: HudView
    private var running = false
    private var processor: CommandProcessor? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action == AssistantService.ACTION_LEVEL) {
                refreshMicPanel(
                    i.getIntExtra(AssistantService.EXTRA_LEVEL, 0),
                    i.getIntExtra(AssistantService.EXTRA_RMS, 0),
                    i.getStringExtra(AssistantService.EXTRA_HEARD) ?: "",
                    i.getStringExtra(AssistantService.EXTRA_WAKE_STATE) ?: "",
                    i.getStringExtra(AssistantService.EXTRA_SOURCE) ?: "",
                    i.getStringExtra(AssistantService.EXTRA_ERROR) ?: "",
                    i.getBooleanExtra(AssistantService.EXTRA_MODEL, false),
                    i.getStringExtra(AssistantService.EXTRA_REPLY) ?: "",
                    i.getBooleanExtra(AssistantService.EXTRA_EN_MODEL, false),
                    i.getIntExtra(AssistantService.EXTRA_FRAMES, 0),
                    i.getStringExtra(AssistantService.EXTRA_RECOGNIZER) ?: "")
                return
            }
            i?.getStringExtra(AssistantService.EXTRA_STATUS)?.let {
                statusView.text = it; running = AssistantService.isRunning
                hud.active = true
                when {
                    it.startsWith("🟢") -> {
                        hud.stateColor = Color.parseColor("#22C55E")
                        hud.stateText = "अब बोलो, सुन रहा हूँ"
                    }
                    it.startsWith("🟠") -> {
                        hud.stateColor = Color.parseColor("#EA580C")
                        hud.stateText = "बोल रहा हूँ"
                    }
                    it.startsWith("⏹") -> {
                        hud.stateColor = Color.parseColor("#6B7280")
                        hud.stateText = "बंद है"
                    }
                    else -> {
                        hud.stateColor = Color.parseColor("#1D4ED8")
                        hud.stateText = "Hey Jarvis बोलो"
                    }
                }
                refreshAlwaysOnPanel()
            }
        }
    }

    private fun refreshMicPanel(level: Int, rms: Int, heard: String,
                                wakeState: String, source: String,
                                error: String, model: Boolean,
                                reply: String = "",
                                enModel: Boolean = false,
                                frames: Int = 0,
                                recognizer: String = "") {
        if (::heardView.isInitialized && heard.isNotBlank())
            heardView.text = "👂 सुना: $heard"
        if (!::micView.isInitialized) return
        val bars = "█".repeat((level / 5).coerceIn(0, 20)) +
            "░".repeat(20 - (level / 5).coerceIn(0, 20))
        val perm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        micView.text = "🎤 Mic level: $bars $level% (RMS $rms)\n" +
            "👂 आखिरी सुना: ${heard.ifBlank { "अभी कुछ नहीं" }}\n" +
            "💤 हालत: ${wakeState.ifBlank { "—" }} • Mic mode: ${source.ifBlank { "—" }}\n" +
            (if (model) "✅ Hindi model तैयार" else "⏳ Hindi model तैयार हो रहा है") +
            (if (enModel) " • ✅ English model तैयार" else " • ⏳ English model तैयार हो रहा है") +
            "\n📡 Service: ${if (AssistantService.isRunning) "चालू" else "बंद"} • Mic frames: $frames/sec" +
            " • Permission: ${if (perm) "✅" else "❌"}" +
            (if (recognizer.isNotBlank()) "\n$recognizer" else "") +
            "\n💬 आखिरी जवाब: ${reply.ifBlank { CommandProcessor.lastReplyText.ifBlank { "अभी कोई जवाब नहीं" } }}" +
            (if (error.isNotBlank()) "\n⚠️ $error" else "")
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

        layout.addView(label("JARVIS AI", 32f, Color.WHITE).apply {
            typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.08f
        })
        layout.addView(label("Your Personal AI Assistant", 15f,
            Color.parseColor("#A5F3FC")))

        hud = HudView(this).apply {
            layoutParams = LinearLayout.LayoutParams(680, 680)
            // v5.1: circle tap NEVER stops listening; it only makes
            // sure JARVIS is on. Listening stays on by itself.
            setOnClickListener {
                // v5.2: circle toggles — बंद है तो चालू, चालू है तो बंद.
                if (AssistantService.isListeningEnabled(this@MainActivity) &&
                    AssistantService.isRunning) stopAssistant() else startAssistant()
            }
        }
        layout.addView(hud)
        layout.addView(label("मैं आपकी क्या मदद कर सकता हूँ?", 19f, Color.WHITE).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#082F49")); cornerRadius = 60f
                setStroke(3, cyan)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(30, 4, 30, 6) }
        })
        layout.addView(label("〰〰〰  🎤  〰〰〰", 20f, cyan))
        layout.addView(label("Hey Jarvis\nया टाइप करके पूछें…", 15f,
            Color.parseColor("#A5F3FC")))
        // Quick tiles like the design: YouTube / WhatsApp / Browser / गाना
        val tiles = GridLayout(this).apply { columnCount = 4 }
        for ((name, cmd) in listOf(
                "▶\nYouTube\nखोलो" to "youtube खोलो",
                "💬\nWhatsApp\nखोलो" to "whatsapp खोलो",
                "🌐\nBrowser\nखोलो" to "browser खोलो",
                "🎵\nगाना\nचलाओ" to "music चलाओ")) {
            tiles.addView(Button(this).apply {
                text = name; textSize = 14f; setTextColor(Color.WHITE)
                background = panelBg(); isAllCaps = false
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(6, 6, 6, 6)
                }
                setOnClickListener {
                    if (processor == null) processor = CommandProcessor(this@MainActivity)
                    statusView.text = "▶ $cmd"; processor?.handle(cmd)
                }
            })
        }
        layout.addView(tiles)

        statusView = label(AssistantService.lastStatus, 18f, Color.parseColor("#E0F2FE")).apply {
            background = panelBg()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 18) }
        }
        layout.addView(statusView)

        alwaysOnView = label("", 15f, Color.parseColor("#A5F3FC")).apply {
            background = panelBg()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 18) }
        }
        layout.addView(alwaysOnView)

        micView = label("🎤 Mic level: —\n👂 आखिरी सुना: अभी कुछ नहीं", 15f,
            Color.parseColor("#A5F3FC")).apply {
            background = panelBg(); gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 10) }
        }
        layout.addView(micView)
        heardView = label("👂 सुना: अभी कुछ नहीं — Hey Jarvis बोलो", 20f,
            Color.parseColor("#A5F3FC")).apply {
            background = panelBg()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, 10) }
        }
        layout.addView(heardView)
        // v5.3 reliable fallback: Google tap-to-talk (hi-IN + en-IN).
        layout.addView(Button(this).apply {
            text = "🎤 बोलकर काम दो (दबाओ और बोलो)"; textSize = 19f
            setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0369A1")); cornerRadius = 28f
                setStroke(3, cyan)
            }
            setPadding(20, 30, 20, 30)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 6, 0, 6) }
            setOnClickListener { startTapToTalk() }
        })
        layout.addView(hudButton("🎤 आवाज़ test करो (दबाकर 5 second बोलो)") {
            try {
                startService(Intent(this, AssistantService::class.java)
                    .setAction(AssistantService.ACTION_MIC_TEST))
                statusView.text = "🎤 Test चल रहा है — 5 second कुछ बोलो, level ऊपर दिखेगा"
            } catch (e: Exception) { startAssistant() }
        })

        // v5.2 essential controls — clean main screen, big orb centre.
        layout.addView(Button(this).apply {
            text = "⏹ बंद करो (JARVIS पूरी तरह बंद)"; textSize = 19f
            setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B91C1C")); cornerRadius = 28f
                setStroke(3, Color.parseColor("#FCA5A5"))
            }
            setPadding(20, 30, 20, 30)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 6) }
            setOnClickListener { stopAssistant() }
        })
        layout.addView(Button(this).apply {
            text = "▶ चालू करो (JARVIS फिर सुनना शुरू करे)"; textSize = 18f
            setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#15803D")); cornerRadius = 28f
                setStroke(3, Color.parseColor("#86EFAC"))
            }
            setPadding(20, 28, 20, 28)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 6, 0, 6) }
            setOnClickListener { startAssistant() }
        })
        layout.addView(hudButton("🔊 आवाज़ test करो (JARVIS बोलेगा)") {
            if (!AssistantService.isListeningEnabled(this)) {
                toast("JARVIS बंद है — पहले हरा चालू करो button दबाओ")
            } else try {
                startService(Intent(this, AssistantService::class.java)
                    .setAction(AssistantService.ACTION_SPEAK_TEST))
                statusView.text = "🔊 JARVIS बोल रहा है — सुनाई दे तो speaker ठीक है"
            } catch (e: Exception) { startAssistant() }
        })
        // Everything long/text-heavy lives in a collapsible panel so
        // the main screen stays a clean Jarvis HUD (Manish, 27 Dec).
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
        }
        layout.addView(hudButton("⚙️ और options दिखाओ / छिपाओ") {
            content.visibility =
                if (content.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        layout.addView(content)
        // Bottom nav like the design: Home / Tasks / Memory / Settings.
        val nav = GridLayout(this).apply { columnCount = 4 }
        for ((name, screen) in listOf(
                "🏠\nHome" to "home", "▦\nTasks" to "tasks",
                "◷\nMemory" to "memory", "⚙️\nSettings" to "settings")) {
            nav.addView(Button(this).apply {
                text = name; textSize = 14f; setTextColor(cyan)
                background = panelBg(); isAllCaps = false
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(4, 10, 4, 4)
                }
                setOnClickListener {
                    when (screen) {
                        "home" -> { content.visibility = View.GONE
                            statusView.text = AssistantService.lastStatus }
                        "tasks" -> { content.visibility = View.VISIBLE
                            statusView.text = "▦ Tasks — क्या करना चाहते हैं? नीचे चुनो या बोलो" }
                        "memory" -> { content.visibility = View.VISIBLE
                            statusView.text = "◷ Memory — नीचे Task history में आपकी गतिविधियाँ हैं" }
                        else -> { content.visibility = View.VISIBLE
                            statusView.text = "⚙️ Settings — नीचे Voice, Permission और AI चाबी के option हैं" }
                    }
                }
            })
        }
        layout.addView(nav)
        // Tasks screen cards (design screen 2) at top of the panel.
        content.addView(label("क्या करना चाहते हैं?", 19f, Color.WHITE))
        for ((title, sub, cmd) in listOf(
                Triple("🪪 PAN Card के लिए आवेदन करो", "मैं खुद वेबसाइट खोलकर मदद करूँगा", "PAN card आवेदन करो"),
                Triple("🏛 सरकारी योजना की जानकारी", "पूरी जानकारी और आवेदन", "सरकारी योजना की जानकारी बताओ"),
                Triple("▶ YouTube पर गाना चलाओ", "जिस गाने का नाम बताइए", "youtube पर गाना चलाओ"),
                Triple("💬 WhatsApp में मैसेज भेजो", "किसे और क्या लिखना है बताएं", "whatsapp खोलो"),
                Triple("🔎 Google पर कुछ खोजो", "जो भी सर्च करना है बताएं", "google पर खोजो"),
                Triple("📞 कॉल लगाओ", "किसे कॉल करना है बताएं", "कॉल लगाओ"),
                Triple("⬇ नया ऐप डाउनलोड करो", "प्ले स्टोर से डाउनलोड करूँगा", "play store खोलो"),
                Triple("••• और भी बहुत कुछ…", "बस बोलिए, मैं कर दूँगा", "आप क्या क्या कर सकते हैं"))) {
            content.addView(hudButton("$title\n$sub  ›") {
                if (processor == null) processor = CommandProcessor(this@MainActivity)
                statusView.text = "▶ $cmd"; saveTaskHistory(cmd)
                processor?.handle(cmd)
            })
        }
        content.addView(label("⚙️ Settings • ◷ Memory • कार्य प्रगति — नीचे", 15f, cyan))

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
        content.addView(chips)



        // ---- JARVIS v5.0: text input + task panel ----
        content.addView(label("⌨ काम लिखकर भी दो", 17f, cyan))
        val taskField = EditText(this).apply {
            hint = "काम लिखो — जैसे: दो into दो, झारखंड की खबर, PAN card आवेदन करो"
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#67E8F9"))
            background = panelBg(); setPadding(28, 26, 28, 26); textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 0) }
        }
        content.addView(taskField)
        content.addView(hudButton("▶ काम करो (JARVIS)") {
            val cmd = taskField.text.toString().trim()
            if (cmd.isBlank()) toast("पहले काम लिखो")
            else {
                if (processor == null) processor = CommandProcessor(this@MainActivity)
                statusView.text = "▶ काम: $cmd\n⏳ JARVIS कर रहा है…"
                saveTaskHistory(cmd)
                val ok = processor?.handle(cmd) ?: false
                if (!ok) statusView.text = "❓ समझ नहीं आया: $cmd"
            }
        })
        content.addView(hudButton("⏸ शांत करो (सिर्फ Hey Jarvis पर जागेगा)") {
            try { startService(Intent(this, AssistantService::class.java)
                .setAction(AssistantService.ACTION_PAUSE)) } catch (e: Exception) {}
            statusView.text = "😌 JARVIS शांत है — Hey Jarvis बोलो, तभी सुनेगा"
        })

        // ---- Browser panel: open / search / read / fill with approval ----
        content.addView(label("🌐 Browser panel — website खोलो, पढ़ो, form भरो (permission से)", 17f, cyan))
        val urlField = EditText(this).apply {
            hint = "Website या search लिखो — जैसे: onlineservices.proteantech.in"
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#67E8F9"))
            background = panelBg(); setPadding(28, 26, 28, 26); textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 10, 0, 0) }
        }
        content.addView(urlField)
        val webView = android.webkit.WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 1000)
                .apply { setMargins(0, 10, 0, 10) }
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = android.webkit.WebViewClient()
        }
        content.addView(webView)
        content.addView(hudButton("🌐 Website खोलो / Search करो") {
            val q = urlField.text.toString().trim()
            if (q.isBlank()) toast("पहले website या search लिखो")
            else {
                val url = when {
                    q.startsWith("http") -> q
                    q.contains(".") && !q.contains(" ") -> "https://$q"
                    else -> "https://www.google.com/search?q=" +
                        java.net.URLEncoder.encode(q, "UTF-8")
                }
                statusView.text = "🌐 खोल रहा हूँ: $url"
                saveTaskHistory("website: $q")
                webView.loadUrl(url)
            }
        })
        content.addView(hudButton("📖 Page पढ़कर बताओ") {
            webView.evaluateJavascript(
                "(function(){return document.title+'\\n'+document.body.innerText.slice(0,1500)})()"
            ) { result ->
                val clean = result?.trim('"')?.replace("\\n", "\n") ?: ""
                statusView.text = if (clean.isBlank()) "Page अभी load नहीं हुआ"
                    else "📖 " + clean.take(1200)
            }
        })
        content.addView(hudButton("✍ Form में लिखो (ऊपर वाले box का text, permission से)") {
            val value = taskField.text.toString().trim()
            if (value.isBlank()) toast("ऊपर काम वाले box में वो लिखो जो form में भरना है")
            else android.app.AlertDialog.Builder(this)
                .setTitle("Form में भरूँ?")
                .setMessage("JARVIS page के पहले खाली box में ये भरेगा:\n$value\nSubmit नहीं करेगा।")
                .setPositiveButton("हाँ, भरो") { _, _ ->
                    val js = "(function(){var v=" + org.json.JSONObject.quote(value) +
                        ";var els=document.querySelectorAll('input:not([type=hidden]):not([type=submit]),textarea');" +
                        "for(var i=0;i<els.length;i++){if(!els[i].value){els[i].focus();els[i].value=v;" +
                        "els[i].dispatchEvent(new Event('input',{bubbles:true}));" +
                        "els[i].dispatchEvent(new Event('change',{bubbles:true}));return 'filled';}}return 'none';})()"
                    webView.evaluateJavascript(js) { r ->
                        statusView.text = if (r?.contains("filled") == true)
                            "✅ Form में भर दिया — check करके खुद आगे बढ़ो, submit आपकी permission से होगा"
                            else "⚠️ खाली box नहीं मिला — page check करो"
                    }
                }
                .setNegativeButton("नहीं", null).show()
        })
        content.addView(hudButton("✅ Submit करो (सिर्फ आपकी permission से)") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Submit करूँ?")
                .setMessage("ये आखिरी कदम है। Page पर सब सही है तो ही हाँ दबाओ। Payment/OTP JARVIS खुद नहीं करेगा।")
                .setPositiveButton("हाँ, submit करो") { _, _ ->
                    val js = "(function(){var b=document.querySelector('button[type=submit],input[type=submit]');" +
                        "if(b){b.click();return 'clicked';}var f=document.querySelector('form');" +
                        "if(f){f.submit();return 'submitted';}return 'none';})()"
                    webView.evaluateJavascript(js) { r ->
                        statusView.text = if (r?.contains("none") == true)
                            "⚠️ Submit button नहीं मिला — page पर खुद दबाओ"
                            else "✅ Submit दबा दिया — result page पर check करो, JARVIS झूठा दावा नहीं करेगा"
                        saveTaskHistory("submit (permission से)")
                    }
                }
                .setNegativeButton("नहीं", null).show()
        })

        // ---- Voice picker ----
        content.addView(label("🎤 आवाज़ चुनो — सुनकर पसंद करो", 17f, cyan))
        val voiceLabel = label("अभी की आवाज़: —", 14f, Color.parseColor("#A5F3FC"))
        content.addView(voiceLabel)
        content.addView(hudButton("🎤 अगली आवाज़ सुनो और रखो") {
            if (processor == null) processor = CommandProcessor(this@MainActivity)
            val names = processor?.hindiVoiceNames() ?: emptyList()
            if (names.isEmpty()) {
                voiceLabel.text = "Phone में Hindi आवाज़ नहीं मिली — Settings में Google TTS Hindi voice download करो"
            } else {
                val current = processor?.currentVoiceName()
                val idx = names.indexOf(current)
                val next = names[(idx + 1) % names.size]
                if (processor?.applyVoice(next) == true)
                    voiceLabel.text = "आवाज़ ${((idx + 1) % names.size) + 1}/${names.size}: $next — अच्छी लगे तो यही रहेगी, नहीं तो फिर दबाओ"
            }
        })

        // ---- Task history / memory ----
        content.addView(label("🗂 Task history", 17f, cyan))
        val historyView = label(taskHistoryText(), 14f, Color.parseColor("#E0F2FE")).apply {
            background = panelBg(); gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 8) }
        }
        content.addView(historyView)
        content.addView(hudButton("🔄 History ताज़ा करो") { historyView.text = taskHistoryText() })
        content.addView(hudButton("🗑 History / memory हटाओ") {
            getSharedPreferences("jarvis_history", MODE_PRIVATE).edit().clear().apply()
            historyView.text = taskHistoryText()
            toast("History हटा दी")
        })
        content.addView(label("🔐 Permission panel — नीचे वाले button से एक-एक permission दो", 17f, cyan))

        content.addView(hudButton("1. Mic, Contacts, Call permission दो") { requestPermissions() })
        content.addView(hudButton("2. Phone lock के लिए Device Admin चालू करो") { enableDeviceAdmin() })
        content.addView(hudButton("3. Battery restriction हटाओ (background के लिए)") { requestBatteryExemption() })
        content.addView(hudButton("4. Back/Home के लिए Accessibility चालू करो") {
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
        content.addView(nameField)
        content.addView(hudButton("5. नाम save करो (दोस्त इसी नाम से बुलाएगी)") {
            val n = nameField.text.toString().trim()
            if (n.isBlank()) toast("पहले नाम लिखो")
            else {
                namePrefs.edit().putString("user_name", n).apply()
                toast("हो गया! अब दोस्त आपको $n बोलेगी")
            }
        })
        content.addView(hudButton("6. दोस्त को Default Assistant बनाओ (Settings)") {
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
        content.addView(hudButton("7. दूसरे app के ऊपर दिखाओ (floating icon)") {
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
        content.addView(label("🧠 मुफ़्त AI दिमाग़ (Gemini) — चाबी सिर्फ़ इसी phone में रहेगी", 16f,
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
        content.addView(keyField)
        content.addView(hudButton("8. मुफ़्त AI चाबी save करो") {
            val k = keyField.text.toString().trim()
            if (k.length < 10) toast("पहले चाबी paste करो")
            else {
                namePrefs.edit().putString("gemini_api_key", k).apply()
                toast("हो गया! अब दोस्त हर सवाल का जवाब सोचकर देगी")
            }
        })
        content.addView(hudButton("9. मुफ़्त चाबी लो (Google AI Studio खोलो)") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://aistudio.google.com/apikey")))
                toast("वहाँ Get API key दबाकर चाबी बनाओ, copy करके ऊपर paste करो")
            } catch (e: Exception) { toast("Browser में aistudio.google.com/apikey खोलो") }
        })
        content.addView(hudButton("10. vivo Autostart / Background चालू करो (screen बंद के लिए ज़रूरी)") {
            openVivoAutostart()
        })
        content.addView(hudButton("▶ JARVIS चालू करो (हमेशा सुनेगा)") { startAssistant() })
        content.addView(hudButton("⏸ शांत करो (Hey Jarvis बोलने पर फिर जागेगा)") { pauseAssistant() })
        content.addView(label("JARVIS v5.3 • Hindi+English सुनना • echo बंद • सुनना हमेशा चालू • screen बंद पर भी Hey Jarvis", 13f, Color.parseColor("#67E8F9")))

        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(layout) })

        // v5.1: listening ALWAYS ON by itself — first open after
        // install/update auto-starts it; no circle tap, ever.
        AssistantService.migrateAlwaysOn(this)
        running = AssistantService.isRunning
        hud.active = true
        refreshAlwaysOnPanel()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) {
            if (AssistantService.isListeningEnabled(this)) startAssistant()
            else statusView.text = "⏹ JARVIS बंद है — चालू करने के लिए हरा “चालू करो” button दबाओ"
        } else requestPermissions()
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
            .apply { addAction(AssistantService.ACTION_LEVEL) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(statusReceiver, filter)
        statusView.text = AssistantService.lastStatus
        running = AssistantService.isRunning
        hud.active = true
        refreshAlwaysOnPanel()
        // v4.2: every app open/resume re-asserts listening (starting an
        // already-running service is harmless; a stale isRunning flag
        // must never leave दोस्त deaf until a circle tap).
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED &&
            AssistantService.isListeningEnabled(this)) startAssistant()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (e: Exception) {}
    }


    private fun saveTaskHistory(task: String) {
        try {
            val prefs = getSharedPreferences("jarvis_history", MODE_PRIVATE)
            val old = prefs.getString("tasks", "") ?: ""
            val lines = (listOf(task) + old.split("\n").filter { it.isNotBlank() }).take(50)
            prefs.edit().putString("tasks", lines.joinToString("\n")).apply()
        } catch (e: Exception) {}
    }

    private fun taskHistoryText(): String {
        val tasks = getSharedPreferences("jarvis_history", MODE_PRIVATE)
            .getString("tasks", "") ?: ""
        return if (tasks.isBlank()) "अभी कोई काम नहीं — Hey Jarvis बोलकर या लिखकर काम दो"
            else tasks.split("\n").mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** v5.3 tap-to-talk fallback: Android/Google SpeechRecognizer
     *  hi-IN + en-IN, partial text shown live, beep muted. Final text
     *  goes to the service command path (same as wake commands). */
    private fun startTapToTalk() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            toast("पहले mic permission दो"); requestPermissions(); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Phone में Google voice recognition नहीं है — Hey Jarvis बोलो")
            return
        }
        try { tapRecognizer?.destroy() } catch (e: Exception) {}
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun muteBeep(mute: Boolean) {
            try {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            } catch (e: Exception) {}
        }
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        tapRecognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                statusView.text = "🎤 बोलो — मैं सुन रहा हूँ…"
                heardView.text = "👂 सुना: …"
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { muteBeep(false) }
            override fun onError(error: Int) {
                muteBeep(false)
                statusView.text = "🎤 आवाज़ नहीं आई (error $error) — फिर दबाकर बोलो, या Hey Jarvis बोलो"
            }
            override fun onResults(results: Bundle?) {
                muteBeep(false)
                val texts = results?.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                val best = texts.firstOrNull()?.trim().orEmpty()
                if (best.isBlank()) {
                    statusView.text = "🎤 कुछ सुनाई नहीं दिया — फिर दबाकर बोलो"
                    return
                }
                heardView.text = "👂 सुना: $best"
                AssistantService.setListeningEnabled(this@MainActivity, true)
                try {
                    startForegroundService(Intent(this@MainActivity,
                        AssistantService::class.java)
                        .setAction(AssistantService.ACTION_COMMAND)
                        .putExtra(AssistantService.EXTRA_COMMAND, best))
                } catch (e: Exception) {
                    if (processor == null) processor = CommandProcessor(this@MainActivity)
                    processor?.handle(best.lowercase())
                }
                statusView.text = "▶ काम: $best"
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val texts = partialResults?.getStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                texts.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                    heardView.text = "👂 सुना: $it"
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra("android.speech.extra.ADDITIONAL_LANGUAGES",
                arrayOf("en-IN", "en-US"))
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        }
        muteBeep(true)
        try { rec.startListening(intent) }
        catch (e: Exception) {
            muteBeep(false)
            toast("Voice recognition शुरू नहीं हुआ — Hey Jarvis बोलो")
        }
    }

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

    private fun stopAssistant() {
        AssistantService.setListeningEnabled(this, false)
        processor?.stopSpeaking()
        try { startService(Intent(this, AssistantService::class.java)
            .setAction(AssistantService.ACTION_STOP)) } catch (e: Exception) {}
        running = false; hud.active = false
        statusView.text = "⏹ JARVIS बंद है — चालू करने के लिए हरा “चालू करो” button दबाओ"
        refreshAlwaysOnPanel()
        toast("JARVIS बंद हो गया")
    }

    private fun startAssistant() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("पहले mic permission दो"); requestPermissions(); return
        }
        AssistantService.setListeningEnabled(this, true)
        AssistantService.ensureAlwaysOn(this)
        running = true; hud.active = true
        refreshAlwaysOnPanel()
        statusView.text = "⏳ JARVIS तैयार हो रहा है… फिर Hey Jarvis बोलकर काम बोलिए"
        toast("JARVIS चालू हो रहा है — Hey Jarvis बोलकर काम बोलिए")
    }

    /** Pause only quiets conversation; wake word still works and
     *  listening itself never turns off. */
    private fun pauseAssistant() {
        try { startService(Intent(this, AssistantService::class.java)
            .setAction(AssistantService.ACTION_PAUSE)) } catch (e: Exception) {}
        hud.active = true
        statusView.text = "😌 JARVIS शांत है — Hey Jarvis बोलो, तभी सुनेगा"
        toast("शांत हो गया — Hey Jarvis बोलने पर जागेगा")
    }

    private fun refreshAlwaysOnPanel() {
        if (!::alwaysOnView.isInitialized) return
        val batteryFree = try {
            getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(packageName)
        } catch (e: Exception) { false }
        val enabled = AssistantService.isListeningEnabled(this)
        alwaysOnView.text =
            (if (enabled) "🟢 JARVIS चालू है — screen बंद/lock पर भी “Hey Jarvis” सुनना चाहिए\n"
             else "⏹ JARVIS बंद है — हरा “चालू करो” button दबाओ\n") +
            (if (batteryFree) "✅ Battery restriction हटी है"
             else "⚠️ Battery restriction लगी है — नीचे button 3 दबाकर हटाओ") +
            "\n⚙️ vivo Autostart: button 10 से JARVIS को background में चालू रहने दो" +
            "\n🎯 Default Assistant: button 6 से JARVIS चुनो"
    }

    /** vivo/iQOO autostart (background startup) settings, with
     *  fallbacks to app settings. One-time tap by Manish. */
    private fun openVivoAutostart() {
        val candidates = listOf(
            ComponentName("com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            ComponentName("com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.PurviewTabActivity"),
            ComponentName("com.iqoo.secure",
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        )
        for (cn in candidates) {
            try {
                startActivity(Intent().setComponent(cn)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                toast("यहाँ JARVIS को Autostart / background में allow करो")
                return
            } catch (e: Exception) {}
        }
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
            toast("Settings में JARVIS > Battery > Unrestricted और Autostart चालू करो")
        } catch (e: Exception) {
            toast("Settings > Apps > JARVIS में Autostart और Battery Unrestricted चालू करो")
        }
    }
}
