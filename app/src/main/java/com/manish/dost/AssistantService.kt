package com.manish.dost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import java.io.File
import android.os.Handler
import android.os.IBinder
import android.media.AudioManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener as AndroidRecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import android.Manifest
import java.util.Locale

/**
 * v3 hands-free wake word, NO mic cycling:
 * One continuous offline Vosk (Hindi model) AudioRecord stream runs in this
 * foreground service. The mic never turns on/off in a loop — it is one steady
 * stream. When "Hey दोस्त / दोस्त" is heard, the rest of the sentence (or the
 * next sentence within 10s) is taken as the command, executed, and the result
 * — or the exact reason for failure — is spoken back in Hindi.
 * While दोस्त itself is speaking, recognition is paused so it does not hear
 * its own voice, then resumed. Works offline; no internet needed to listen.
 *
 * v3.2 self-echo fix: the old code resumed recognition on a FIXED timer
 * (2–4.5s) that often expired while TTS was still speaking a long reply
 * (e.g. "contacts में … दोनों मिले, किसे call करूँ"), so दोस्त heard its own
 * voice as a new command and looped. Now the recognizer is hard-paused
 * synchronously BEFORE TTS audio starts, stays paused until the real
 * UtteranceProgressListener reports every utterance done/error, plus a
 * 1.1s cooldown; results arriving during speech/cooldown and text matching
 * recently spoken TTS are discarded as echo.
 */
class AssistantService : Service(), RecognitionListener {
    private var model: Model? = null
    private var speechService: SpeechService? = null
    private lateinit var processor: CommandProcessor
    private val handler = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var awaitingCommandUntil = 0L
    @Volatile private var busyUntil = 0L  // one task at a time
    @Volatile private var ttsActive = false
    @Volatile private var ignoreResultsUntil = 0L // speech + cooldown + grace
    private var awaitingAfterSpeech = false // wake-only: next sentence = command
    // Conversation mode (Manish, 27 Dec 2026): हे दोस्त only the FIRST
    // time; after that commands work WITHOUT wake word for a window
    // refreshed after every command, like Google Assistant.
    @Volatile private var conversationUntil = 0L
    // v3.6: conversation mode is INDEFINITE once woken. The old 45/90s
    // window expired during silence/Google re-listen cycles (each restart
    // did not refresh it), forcing "hey दोस्त" again and again.
    @Volatile private var conversationMode = false
    private var noSpeechStreak = 0
    private var lastCommandText = ""
    private var lastCommandAt = 0L
    // v3.5 hybrid recognition: Vosk small Hindi hears English app names
    // badly (WhatsApp -> YouTube). Vosk now ONLY listens for the wake word;
    // the actual command is heard by Google SpeechRecognizer (hi-IN),
    // which understands Hindi + English far better. Vosk is the fallback
    // when Google recognition is unavailable / offline.
    private var googleRecognizer: SpeechRecognizer? = null
    @Volatile private var googleListening = false
    @Volatile private var voskRunning = false
    private var googleErrors = 0
    private var googleAvailable: Boolean? = null
    private var savedMusicVolume = -1
    private var wakeLock: PowerManager.WakeLock? = null
    // v4.1 wake reliability: watchdog + model retry + overlay state.
    private var overlay: DostOverlay? = null
    @Volatile private var modelLoading = false
    @Volatile private var lastVoskCallbackAt = 0L
    @Volatile private var lastError: String? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            if (destroyed) return
            try { watchdogTick() } catch (e: Exception) {}
            handler.postDelayed(this, 20000)
        }
    }
    private val resumeRunnable: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || processor.isSpeaking) return
            if (processor.isAnswering) {
                if (System.currentTimeMillis() - processor.answeringSince > 45000) {
                    processor.forceResetAnswering()
                    processor.speak("दोस्त, internet धीमा है, जवाब नहीं आ पाया, फिर पूछो")
                    return
                }
                handler.postDelayed(this, 600); return
            }
        busyUntil = 0L
        val now = System.currentTimeMillis()
        if (awaitingAfterSpeech || processor.awaitingReply) {
            // Question was asked: Manish's NEXT sentence (after cooldown) is
            // the command/answer — दोस्त's own question can never be it.
            awaitingAfterSpeech = false
            awaitingCommandUntil = now + 20000
            setStatus("🎧 हाँ दोस्त, बोलिए…")
            startGoogleListening()
        } else if (conversationMode) {
            // Conversation mode (indefinite): Google hears the next
            // command, no wake word needed, ever, until "सो जाओ".
            conversationUntil = Long.MAX_VALUE / 2
            setStatus("🎧 सुन रहा हूँ — काम बोलिए, Hey दोस्त ज़रूरी नहीं")
            startGoogleListening()
        } else {
            resumeVosk()
            setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
        }
        }
    }
    // Safety net only: if TTS callbacks somehow never fire, don't stay deaf.
    private val speechWatchdog: Runnable = Runnable {
        if (!destroyed && ttsActive) onSpeechFinished()
    }

    /** Called synchronously from speak() BEFORE TTS audio starts. */
    private fun onSpeechStart() {
        overlay?.state = DostOverlay.State.SPEAKING
        cancelGoogleListening()
        ttsActive = true
        busyUntil = Long.MAX_VALUE / 2
        ignoreResultsUntil = Long.MAX_VALUE / 2
        handler.removeCallbacks(resumeRunnable)
        handler.removeCallbacks(speechWatchdog)
        handler.postDelayed(speechWatchdog, 30000)
        try { speechService?.setPause(true) } catch (e: Exception) {}
    }

    /** All TTS utterances done/error: cooldown, then resume listening. */
    private fun onSpeechFinished() {
        overlay?.state = DostOverlay.State.LISTENING
        if (!ttsActive) return
        ttsActive = false
        handler.removeCallbacks(speechWatchdog)
        val resumeAt = System.currentTimeMillis() + COOLDOWN_MS
        busyUntil = resumeAt
        // Discard anything the recognizer emits from audio buffered during
        // speech, plus a short grace window for echo tail/reverb.
        ignoreResultsUntil = resumeAt + ECHO_GRACE_MS
        handler.removeCallbacks(resumeRunnable)
        handler.postDelayed(resumeRunnable, COOLDOWN_MS)
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        processor = CommandProcessor(this)
        processor.onSpeechStart = { onSpeechStart() }
        processor.onSpeechFinished = { handler.post { onSpeechFinished() } }
        // Android 14+: FGS type must be passed explicitly or the service
        // dies on start (mic never listens until a manual tap retries).
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID,
                    buildNotification("दोस्त सुन रही है"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification("दोस्त सुन रही है"))
            }
        } catch (e: Exception) {
            lastError = "foreground: ${e.message}"
            try { startForeground(NOTIFICATION_ID, buildNotification("दोस्त सुन रही है")) }
            catch (e2: Exception) {}
        }
        overlay = DostOverlay(this)
        overlay?.state = DostOverlay.State.LISTENING
        overlay?.show()
        registerUnlockReceiver()
        handler.postDelayed(watchdog, 20000)
        try {
            // Keep CPU awake so "हे दोस्त" is heard with screen off.
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dost:listening")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire()
        } catch (e: Exception) {}
        setStatus("⏳ दोस्त तैयार हो रही है (पहली बार थोड़ा समय लगेगा)…")
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            lastError = "mic permission नहीं है"
            setStatus("⚠️ Mic permission नहीं है — app में button 1 से permission दो, फिर हे दोस्त सुनूँगी")
            overlay?.state = DostOverlay.State.OFF
        }
        loadModel()
    }


    /**
     * Load the bundled Hindi Vosk model. Retry path (v4.1): a stale or
     * half-unpacked model dir from an update must not leave दोस्त deaf —
     * delete it and unpack again; last resort, copy assets by hand.
     */
    private fun loadModel(attempt: Int = 0) {
        if (destroyed || model != null || modelLoading) return
        modelLoading = true
        StorageService.unpack(this, "model-hi", "model",
            { unpacked: Model ->
                modelLoading = false
                model = unpacked
                lastError = null
                if (!destroyed) startListening()
            },
            { exception: IOException ->
                modelLoading = false
                lastError = "model: ${exception.message}"
                when {
                    attempt == 0 -> {
                        // Wipe possibly-corrupt unpack and retry once.
                        try { File(filesDir, "model").deleteRecursively() }
                        catch (e: Exception) {}
                        setStatus("⏳ Voice model फिर से तैयार कर रही हूँ…")
                        handler.postDelayed({ loadModel(1) }, 500)
                    }
                    attempt == 1 -> {
                        // Manual asset copy fallback.
                        Thread {
                            try {
                                val dest = File(filesDir, "model-hi-copy")
                                if (!File(dest, "am/final.mdl").exists()) {
                                    dest.deleteRecursively(); dest.mkdirs()
                                    copyAssetDir("model-hi", dest)
                                }
                                val m = Model(dest.absolutePath)
                                handler.post {
                                    model = m; lastError = null
                                    if (!destroyed) startListening()
                                }
                            } catch (e: Exception) {
                                handler.post {
                                    lastError = "model copy: ${e.message}"
                                    setStatus("⚠️ Voice model तैयार नहीं हो पाया: ${e.message}")
                                    overlay?.state = DostOverlay.State.OFF
                                }
                            }
                        }.start()
                    }
                    else -> setStatus("⚠️ Voice model तैयार नहीं हो पाया: ${exception.message}")
                }
            })
    }

    private fun copyAssetDir(assetPath: String, dest: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            assets.open(assetPath).use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            return
        }
        dest.mkdirs()
        for (child in children) copyAssetDir("$assetPath/$child", File(dest, child))
    }

    /** Screen unlock / screen on: make sure listening is alive. */
    private fun registerUnlockReceiver() {
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    if (!destroyed) ensureListening()
                }
            }
            unlockReceiver = receiver
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(receiver, filter)
        } catch (e: Exception) {}
    }

    /** Idempotent: whatever state we are in, end up listening. */
    private fun ensureListening() {
        if (destroyed || ttsActive || processor.isSpeaking) return
        overlay?.show()
        overlay?.state = DostOverlay.State.LISTENING
        when {
            model == null -> loadModel()
            googleListening -> {}
            conversationMode -> startGoogleListening()
            voskRunning -> try { speechService?.setPause(false) }
                catch (e: Exception) { restartVosk() }
            else -> startListening(greet = false)
        }
    }

    private fun restartVosk() {
        try { speechService?.stop() } catch (e: Exception) {}
        try { speechService?.shutdown() } catch (e: Exception) {}
        speechService = null
        voskRunning = false
        if (!destroyed && !ttsActive && !processor.isSpeaking)
            startListening(greet = false)
    }

    /** Every 20s: dead recognizer / dead model / lost overlay -> revive. */
    private fun watchdogTick() {
        if (ttsActive || processor.isSpeaking) return
        overlay?.show()
        val now = System.currentTimeMillis()
        when {
            model == null -> if (!modelLoading) loadModel()
            !voskRunning && !googleListening -> ensureListening()
            // Vosk stream silent for 3+ minutes in wake mode: the
            // AudioRecord may have died (vivo mic reclaim). Restart it.
            voskRunning && !conversationMode && lastVoskCallbackAt > 0 &&
                now - lastVoskCallbackAt > 180000 -> {
                lastError = "mic stream रुकी थी, फिर चालू की"
                restartVosk()
            }
        }
        // Keep the persistent notification honest.
        setStatus(lastStatus)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_WAKE) {
            // Default-assistant invocation (assist gesture / power button /
            // locked screen): straight into conversation mode, listen now.
            conversationMode = true
            conversationUntil = Long.MAX_VALUE / 2
            if (model != null && !ttsActive && !processor.isSpeaking) {
                processor.speak("हाँ दोस्त, बोलो, क्या काम है?")
            }
        }
        // Any (re)start — app open, boot, unlock, default assistant —
        // must end with दोस्त actually listening, no tap needed.
        if (intent?.action != ACTION_WAKE) ensureListening()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // v3.9: swiping the app away must not kill wake listening.
        try {
            startForegroundService(Intent(this, AssistantService::class.java))
        } catch (e: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        cancelGoogleListening()
        try { googleRecognizer?.destroy() } catch (e: Exception) {}
        googleRecognizer = null
        restoreBeepVolume()
        try { speechService?.stop() } catch (e: Exception) {}
        try { speechService?.shutdown() } catch (e: Exception) {}
        speechService = null
        try { model?.close() } catch (e: Exception) {}
        try { wakeLock?.release() } catch (e: Exception) {}
        wakeLock = null
        handler.removeCallbacks(watchdog)
        try { unlockReceiver?.let { unregisterReceiver(it) } }
        catch (e: Exception) {}
        overlay?.state = DostOverlay.State.OFF
        overlay?.hide(); overlay = null
        processor.shutdown()
        setStatus("⏹ दोस्त बंद है — app खोलते ही खुद चालू हो जाएगी", notify = false)
        super.onDestroy()
    }

    private fun startListening(greet: Boolean = true) {
        val m = model ?: return
        if (voskRunning) {
            try { speechService?.setPause(false) } catch (e: Exception) {}
            return
        }
        try {
            val recognizer = Recognizer(m, 16000.0f)
            speechService = SpeechService(recognizer, 16000.0f)
            speechService?.startListening(this)
            voskRunning = true
            lastVoskCallbackAt = System.currentTimeMillis()
            setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
            if (greet) {
                // speak() hard-pauses recognition before audio starts (v3.2).
                processor.speak("हे दोस्त, मैं आ गई! Hey दोस्त बोलकर काम बोल देना")
            }
        } catch (e: Exception) {
            lastError = "mic: ${e.message}"; setStatus("⚠️ Mic शुरू नहीं हो पाया: ${e.message} — app में mic permission check करो")
            processor.speak("Mic शुरू नहीं हो पाया। Mic permission देकर फिर चालू कीजिए")
        }
    }

    private fun setStatus(text: String, notify: Boolean = true) {
        lastStatus = text
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, text))
        if (notify && !destroyed) {
            try {
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification(text))
            } catch (e: Exception) {}
        }
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "dost_listening"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "दोस्त Assistant", NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId)
            .setContentTitle("दोस्त सुन रही है").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "बंद करो", stop)
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    private val wakeWords = listOf("हे दोस्त", "हेलो दोस्त", "हैलो दोस्त",
        "है दोस्त", "ए दोस्त", "ओ दोस्त", "hey dost", "hello dost",
        "दोस्तों", "दोस्त", "dost", "दोस", "दोस्तो")

    /**
     * Text after the wake word, or null if no wake word present.
     * v4.1 loose matching: Vosk Hindi often hears हे दोस्त as है दोस्त /
     * दोस्तो / दोस — a token within edit-distance 1 of दोस्त/dost counts.
     * दोस्त alone wakes her too.
     */
    private fun afterWake(text: String): String? {
        val lower = text.lowercase(Locale.ROOT).trim()
        for (w in wakeWords) {
            val idx = lower.indexOf(w)
            if (idx >= 0) return lower.substring(idx + w.length).trim()
        }
        val tokens = lower.split(" ").filter { it.isNotBlank() }
        for (i in tokens.indices) {
            val t = tokens[i]
            if (t.contains("दोस्त") || editDistance(t, "दोस्त") <= 1 ||
                editDistance(t, "dost") <= 1) {
                return tokens.drop(i + 1).joinToString(" ").trim()
            }
        }
        return null
    }

    private fun editDistance(a: String, b: String): Int {
        if (kotlin.math.abs(a.length - b.length) > 1) return 2
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1,
                    prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    private fun isStopListening(command: String): Boolean {
        val t = command.lowercase(Locale.ROOT)
        return listOf("सो जाओ", "सुनना बंद", "बंद हो जाओ", "चुप हो जाओ",
            "stop listening", "so jao").any { t.contains(it) }
    }


    /** "हे दोस्त" is only a code word: strip it completely from the start
     *  so it never leaks into the command or a contact name. */
    private fun stripWake(command: String): String {
        var cmd = command.trim()
        val re = Regex(
            "^(hey|hello|हेलो|हैलो|हे|हेड|ए|ओ)?\\s*(दोस्तों|दोस्त|dosto|dost)\\s*[,।]?\\s*",
            RegexOption.IGNORE_CASE)
        while (true) {
            val next = re.replaceFirst(cmd, "").trim()
            if (next == cmd || next.isBlank()) break
            cmd = next
        }
        return cmd
    }

    private fun executeCommand(rawCommand: String, heardFull: String) {
        val command = stripWake(rawCommand)
        if (command.isBlank()) {
            conversationMode = true
            processor.speak("हाँ दोस्त, बोलो, क्या काम है?")
            return
        }
        if (isStopListening(command)) {
            conversationMode = false
            conversationUntil = 0
            awaitingCommandUntil = 0
            processor.speak("ठीक है दोस्त, सो रही हूँ। Hey दोस्त बोलोगे तो जाग जाऊँगी")
            return
        }
        conversationMode = true
        val now = System.currentTimeMillis()
        if (command == lastCommandText && now - lastCommandAt < 4000) return
        lastCommandText = command; lastCommandAt = now
        setStatus("👂 सुना: “$heardFull”\n▶ काम: $command")
        Toast.makeText(this, "सुना: $heardFull", Toast.LENGTH_SHORT).show()
        // Busy from now until TTS actually finishes + cooldown (v3.2).
        busyUntil = Long.MAX_VALUE / 2
        conversationUntil = Long.MAX_VALUE / 2 // indefinite conversation mode
        val handled = try {
            processor.handle(command)
        } catch (t: Throwable) {
            processor.speak("ये काम नहीं हो पाया दोस्त")
            true
        }
        if (!handled) {
            // Always speak WHY it could not be done.
            processor.speak("समझ नहीं आया दोस्त, फिर से बोलो")
            setStatus("❓ समझ नहीं आया — सुना था: “$heardFull”")
        }
        if (!processor.isSpeaking && !processor.isAnswering) {
            // Path that spoke nothing: ALWAYS say something, never silence.
            processor.speak("समझ नहीं आया दोस्त, फिर से बोलो")
        }
    }

    private fun onHeardText(text: String) {
        val clean = text.trim()
        if (clean.isBlank() || destroyed) return
        val now = System.currentTimeMillis()
        // One task at a time + self-echo guard: while दोस्त is speaking, in
        // cooldown, or within the echo grace window, discard everything —
        // wake words included. No prompt until this task is done.
        if (ttsActive || processor.isSpeaking) return
        if (now < busyUntil || now < ignoreResultsUntil) return
        if (now - processor.lastSpeechEndedAt < 3000 && processor.isEcho(clean)) return
        val rest = afterWake(clean)
        when {
            rest != null && rest.length >= 3 && isLowRiskExact(rest) -> {
                awaitingCommandUntil = 0
                executeCommand(rest, clean)
            }
            rest != null && rest.length >= 3 -> {
                // Vosk heard wake + something, but its command hearing is
                // unreliable (WhatsApp -> YouTube). Google hears it properly.
                awaitingAfterSpeech = true
                awaitingCommandUntil = 0
                conversationMode = true
                conversationUntil = Long.MAX_VALUE / 2
                processor.speak("हाँ दोस्त, बोलो, क्या काम है?")
            }
            rest != null -> {
                // Only "Hey दोस्त" heard — sentence AFTER the reply+cooldown
                // is the command (awaiting window opens in resumeRunnable).
                awaitingAfterSpeech = true
                awaitingCommandUntil = 0
                conversationMode = true
                conversationUntil = Long.MAX_VALUE / 2
                processor.speak("हाँ दोस्त, बोलो, क्या काम है?")
            }
            now < awaitingCommandUntil -> {
                awaitingCommandUntil = 0
                executeCommand(clean.lowercase(Locale.ROOT), clean)
            }
            conversationMode -> {
                // Conversation mode: no wake word needed.
                executeCommand(clean.lowercase(Locale.ROOT), clean)
            }
            isClearCommand(clean) -> {
                // Clear commands always work without wake word.
                executeCommand(clean.lowercase(Locale.ROOT), clean)
            }
            else -> {
                // Background speech: ignore, keep listening.
                setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
            }
        }
    }

    /** Very clear command phrases accepted even without wake word. */
    private fun isClearCommand(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        val device = listOf("flashlight", "टॉर्च", "टार्च", "फ्लैशलाइट", "लाइट", "बत्ती")
            .any { t.contains(it) } &&
            listOf("on", "off", "ऑन", "ऑफ", "चालू", "बंद", "बन्द", "जला", "बुझा")
                .any { t.contains(it) }
        val openApp = listOf("खोलो", "open", "खोल").any { t.contains(it) } &&
            listOf("whatsapp", "व्हाट्सएप", "youtube", "यूट्यूब", "facebook", "फेसबुक",
                "instagram", "इंस्टाग्राम", "camera", "कैमरा", "gallery", "गैलरी")
                .any { t.contains(it) }
        val call = listOf("कॉल", "काल", "call").any { t.contains(it) } &&
            t.split(" ").size >= 3
        val nav = t == "back करो" || t == "बैक करो" || t == "home जाओ" || t == "होम जाओ"
        val news = listOf("खबर सुनाओ", "खबर बताओ", "news सुनाओ", "न्यूज़ सुनाओ")
            .any { t.contains(it) }
        return device || openApp || call || nav || news
    }


    /** Low-risk commands Vosk hearing is trusted for (no app/call names). */
    private fun isLowRiskExact(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        val torch = listOf("flashlight", "टॉर्च", "टार्च", "फ्लैशलाइट", "बत्ती", "लाइट")
            .any { t.contains(it) }
        val nav = listOf("back", "बैक", "home", "होम", "पीछे").any { t.contains(it) }
        val exactApp = listOf("whatsapp", "व्हाट्सएप", "वाट्सएप").any { t.contains(it) }
        return torch || nav || exactApp
    }

    private fun resumeVosk() {
        if (destroyed) return
        if (voskRunning) {
            try { speechService?.setPause(false) } catch (e: Exception) {}
        } else {
            startListening(greet = false)
        }
    }

    private fun stopVoskForGoogle() {
        if (!voskRunning) return
        voskRunning = false
        try { speechService?.stop() } catch (e: Exception) {}
        try { speechService?.shutdown() } catch (e: Exception) {}
        speechService = null
    }

    private fun muteBeep() {
        try {
            val am = getSystemService(AudioManager::class.java)
            if (savedMusicVolume < 0) {
                savedMusicVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        } catch (e: Exception) {}
    }

    private fun restoreBeepVolume() {
        if (savedMusicVolume < 0) return
        try {
            getSystemService(AudioManager::class.java)
                .setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
        } catch (e: Exception) {}
        savedMusicVolume = -1
    }

    private fun cancelGoogleListening() {
        if (!googleListening) return
        googleListening = false
        try { googleRecognizer?.cancel() } catch (e: Exception) {}
        restoreBeepVolume()
    }

    /**
     * Google SpeechRecognizer hears the command (hi-IN: Hindi + English
     * mix, and much Nagpuri/Khortha which is Hindi-close Devanagari).
     * Falls back to Vosk command hearing if unavailable/offline.
     */
    private fun startGoogleListening() {
        if (destroyed || googleListening || ttsActive || processor.isSpeaking) return
        val available = googleAvailable ?: try {
            SpeechRecognizer.isRecognitionAvailable(this)
        } catch (e: Exception) { false }
        googleAvailable = available
        if (!available) { fallbackToVosk(); return }
        stopVoskForGoogle()
        // Small delay so Vosk fully releases the mic before Google takes it.
        handler.postDelayed({
            if (destroyed || ttsActive || processor.isSpeaking || googleListening) return@postDelayed
            try {
                if (googleRecognizer == null) {
                    googleRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                    googleRecognizer?.setRecognitionListener(googleListener)
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra("android.speech.extra.ADDITIONAL_LANGUAGES",
                        arrayOf("en-IN", "hi-IN"))
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2500L)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                }
                muteBeep()
                googleListening = true
                googleRecognizer?.startListening(intent)
                setStatus("🎧 सुन रही हूँ दोस्त — काम बोलो")
            } catch (e: Exception) {
                googleListening = false
                restoreBeepVolume()
                fallbackToVosk()
            }
        }, 300)
    }

    private fun fallbackToVosk() {
        // Google unavailable/offline: Vosk hears commands meanwhile, but
        // conversation mode stays ON and Google is retried periodically.
        awaitingCommandUntil = System.currentTimeMillis() + 20000
        resumeVosk()
        setStatus("🎧 सुन रहा हूँ — काम बोलिए")
        if (conversationMode) {
            handler.postDelayed({
                if (!destroyed && conversationMode && !ttsActive &&
                    !processor.isSpeaking && !googleListening) {
                    googleErrors = 0
                    startGoogleListening()
                }
            }, 30000)
        }
    }

    private fun googleWindowActive(): Boolean {
        val now = System.currentTimeMillis()
        return conversationMode || now < awaitingCommandUntil ||
            processor.awaitingReply
    }

    private val googleListener: AndroidRecognitionListener =
        object : AndroidRecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { restoreBeepVolume() }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {
                val list = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val first = list?.firstOrNull()?.trim().orEmpty()
                if (first.isNotBlank()) setStatus("👂 सुन रही हूँ: “$first”")
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onResults(results: Bundle?) {
                googleListening = false
                restoreBeepVolume()
                googleErrors = 0
                noSpeechStreak = 0
                val list = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?: arrayListOf()
                val best = pickBestResult(list)
                if (best.isBlank()) { onGoogleNoSpeech(); return }
                awaitingCommandUntil = 0
                val rest = afterWake(best)
                val command = if (rest != null && rest.length >= 3) rest
                    else best.lowercase(Locale.ROOT)
                executeCommand(command, best)
            }
            override fun onError(error: Int) {
                googleListening = false
                restoreBeepVolume()
                if (destroyed || ttsActive || processor.isSpeaking) return
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onGoogleNoSpeech()
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    SpeechRecognizer.ERROR_SERVER -> {
                        // Offline: Vosk fallback hears the command.
                        googleErrors++
                        if (googleErrors >= 2) fallbackToVosk()
                        else handler.postDelayed({
                            if (!destroyed && !ttsActive &&
                                !processor.isSpeaking) startGoogleListening()
                        }, 600)
                    }
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_CLIENT -> {
                        try { googleRecognizer?.destroy() } catch (e: Exception) {}
                        googleRecognizer = null
                        handler.postDelayed({
                            if (googleWindowActive()) startGoogleListening()
                            else resumeVosk()
                        }, 700)
                    }
                    else -> {
                        googleErrors++
                        if (googleErrors >= 3) fallbackToVosk()
                        else if (googleWindowActive())
                            handler.postDelayed({ startGoogleListening() }, 600)
                        else resumeVosk()
                    }
                }
            }
        }

    private fun onGoogleNoSpeech() {
        if (destroyed || ttsActive || processor.isSpeaking) return
        if (conversationMode || googleWindowActive()) {
            // Indefinite conversation mode: quietly re-listen forever
            // (gentle backoff, no beep, no prompt, no wake word needed).
            noSpeechStreak++
            val delay = if (noSpeechStreak > 6) 1500L else 450L
            handler.postDelayed({
                if (!destroyed && !ttsActive && !processor.isSpeaking &&
                    !googleListening) startGoogleListening()
            }, delay)
        } else {
            resumeVosk()
            setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
        }
    }

    /** Prefer the alternative containing a known command/app/question word. */
    private fun pickBestResult(list: List<String>): String {
        val clean = list.map { it.trim() }.filter { it.isNotBlank() }
        if (clean.isEmpty()) return ""
        val keys = listOf("whatsapp", "व्हाट्सएप", "youtube", "यूट्यूब", "call",
            "कॉल", "फोन", "flashlight", "टॉर्च", "खोल", "बंद", "चालू", "खबर",
            "न्यूज़", "news", "back", "बैक", "गाना", "मौसम", "कौन", "क्या",
            "कैसे", "कब", "कहाँ", "बताओ", "बताव", "सुनाओ", "सुनाव", "लगाओ", "लगाव")
        var best = clean[0]
        var bestScore = -1
        for (c in clean) {
            val lower = c.lowercase(Locale.ROOT)
            var score = 0
            for (k in keys) if (lower.contains(k)) score++
            if (score > bestScore) { bestScore = score; best = c }
        }
        return best
    }

    override fun onPartialResult(hypothesis: String?) {
        lastVoskCallbackAt = System.currentTimeMillis()
        if (hypothesis.isNullOrBlank() || ttsActive || processor.isSpeaking) return
        if (System.currentTimeMillis() < ignoreResultsUntil) return
        try {
            val partial = JSONObject(hypothesis).optString("partial").trim()
            val rest = if (partial.length >= 3) afterWake(partial) else null
            if (rest != null) {
                setStatus("👂 सुन रहा हूँ: “$partial”")
                // Wake caught mid-sentence: switch to Google NOW so it
                // hears the actual command that follows, accurately.
                if (rest.isBlank() && !googleListening &&
                    System.currentTimeMillis() >= busyUntil) {
                    conversationMode = true
                    conversationUntil = Long.MAX_VALUE / 2
                    awaitingCommandUntil = System.currentTimeMillis() + 20000
                    startGoogleListening()
                }
            }
        } catch (e: Exception) {}
    }

    override fun onResult(hypothesis: String?) {
        lastVoskCallbackAt = System.currentTimeMillis()
        if (hypothesis.isNullOrBlank()) return
        try {
            onHeardText(JSONObject(hypothesis).optString("text"))
        } catch (e: Exception) {}
    }

    override fun onFinalResult(hypothesis: String?) = onResult(hypothesis)

    override fun onError(exception: Exception?) {
        // v4.1: do NOT speak here — TTS pauses the mic and the spoken
        // instruction itself kept दोस्त deaf. Just restart quietly and
        // put the reason in status/notification for Manish to see.
        val msg = exception?.message ?: "unknown"
        lastError = msg
        lastVoskCallbackAt = System.currentTimeMillis()
        setStatus("⚠️ सुनने में दिक्कत ($msg) — खुद फिर चालू कर रही हूँ, हे दोस्त बोलो")
        overlay?.state = DostOverlay.State.OFF
        handler.postDelayed({
            if (!destroyed && !ttsActive && !processor.isSpeaking) {
                overlay?.state = DostOverlay.State.LISTENING
                restartVosk()
            }
        }, 3000)
    }

    override fun onTimeout() {
        setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
    }

    companion object {
        const val ACTION_STOP = "com.manish.dost.STOP"
        const val ACTION_WAKE = "com.manish.dost.WAKE"
        const val ACTION_STATUS = "com.manish.dost.STATUS"
        const val EXTRA_STATUS = "status"
        const val EXTRA_CONTINUOUS = "continuous"
        @Volatile var isRunning: Boolean = false
        @Volatile var lastStatus: String =
            "🎧 दोस्त खुद चालू हो जाएगी — बस Hey दोस्त बोलिए"
        private const val NOTIFICATION_ID = 1001
        private const val COOLDOWN_MS = 1100L   // silence after TTS ends
        private const val ECHO_GRACE_MS = 700L  // discard buffered echo results
    }
}
