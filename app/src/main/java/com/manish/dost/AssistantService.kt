package com.manish.dost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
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
    private var lastCommandText = ""
    private var lastCommandAt = 0L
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
        try { speechService?.setPause(false) } catch (e: Exception) {}
        busyUntil = 0L
        val now = System.currentTimeMillis()
        if (awaitingAfterSpeech || processor.awaitingReply) {
            // Question was asked: Manish's NEXT sentence (after cooldown) is
            // the command/answer — दोस्त's own question can never be it.
            awaitingAfterSpeech = false
            awaitingCommandUntil = now + 12000
            setStatus("🎧 हाँ मनीष, बोलिए…")
        } else {
            // Silently keep listening: conversation window (45s) accepts
            // commands without हे दोस्त; no spoken prompt between tasks.
            if (conversationUntil > 0L) conversationUntil = now + 45000
            setStatus("🎧 सुन रहा हूँ — काम बोलिए, Hey दोस्त ज़रूरी नहीं")
        }
        }
    }
    // Safety net only: if TTS callbacks somehow never fire, don't stay deaf.
    private val speechWatchdog: Runnable = Runnable {
        if (!destroyed && ttsActive) onSpeechFinished()
    }

    /** Called synchronously from speak() BEFORE TTS audio starts. */
    private fun onSpeechStart() {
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
        processor = CommandProcessor(this)
        processor.onSpeechStart = { onSpeechStart() }
        processor.onSpeechFinished = { handler.post { onSpeechFinished() } }
        startForeground(NOTIFICATION_ID, buildNotification("दोस्त तैयार हो रहा है…"))
        setStatus("⏳ दोस्त तैयार हो रहा है (पहली बार थोड़ा समय लगेगा)…")
        // Unpack bundled Hindi model from assets, then start continuous listening.
        StorageService.unpack(this, "model-hi", "model",
            { unpacked: Model ->
                model = unpacked
                if (!destroyed) startListening()
            },
            { exception: IOException ->
                val msg = "⚠️ Voice model तैयार नहीं हो पाया: ${exception.message}"
                setStatus(msg)
                processor.speak("माफ़ कीजिए, voice model तैयार नहीं हो पाया, इसलिए मैं सुन नहीं पाऊँगा")
            })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        try { speechService?.stop() } catch (e: Exception) {}
        try { speechService?.shutdown() } catch (e: Exception) {}
        speechService = null
        try { model?.close() } catch (e: Exception) {}
        processor.shutdown()
        setStatus("⏹ दोस्त बंद है — चालू करने के लिए बीच वाला गोला दबाइए", notify = false)
        super.onDestroy()
    }

    private fun startListening() {
        val m = model ?: return
        try {
            val recognizer = Recognizer(m, 16000.0f)
            speechService = SpeechService(recognizer, 16000.0f)
            speechService?.startListening(this)
            setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
            // speak() hard-pauses recognition before audio starts (v3.2).
            processor.speak("हे दोस्त, मैं आ गई! Hey दोस्त बोलकर काम बोल देना")
        } catch (e: Exception) {
            setStatus("⚠️ Mic शुरू नहीं हो पाया: ${e.message}")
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
            .setContentTitle("दोस्त Assistant — सुन रहा है").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "बंद करो", stop)
            .setOngoing(true).build()
    }

    private val wakeWords = listOf("हे दोस्त", "हेलो दोस्त", "ए दोस्त", "ओ दोस्त",
        "hey dost", "hello dost", "दोस्तों", "दोस्त", "dost")

    /** Text after the wake word, or null if no wake word present. */
    private fun afterWake(text: String): String? {
        val lower = text.lowercase(Locale.ROOT)
        for (w in wakeWords) {
            val idx = lower.indexOf(w)
            if (idx >= 0) return lower.substring(idx + w.length).trim()
        }
        return null
    }

    private fun executeCommand(command: String, heardFull: String) {
        val now = System.currentTimeMillis()
        if (command == lastCommandText && now - lastCommandAt < 4000) return
        lastCommandText = command; lastCommandAt = now
        setStatus("👂 सुना: “$heardFull”\n▶ काम: $command")
        Toast.makeText(this, "सुना: $heardFull", Toast.LENGTH_SHORT).show()
        // Busy from now until TTS actually finishes + cooldown (v3.2).
        busyUntil = Long.MAX_VALUE / 2
        conversationUntil = now + 90000 // refreshed every command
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
            rest != null && rest.length >= 3 -> {
                awaitingCommandUntil = 0
                executeCommand(rest, clean)
            }
            rest != null -> {
                // Only "Hey दोस्त" heard — sentence AFTER the reply+cooldown
                // is the command (awaiting window opens in resumeRunnable).
                awaitingAfterSpeech = true
                awaitingCommandUntil = 0
                conversationUntil = now + 90000
                processor.speak("हाँ दोस्त, बोलो, क्या काम है?")
            }
            now < awaitingCommandUntil -> {
                awaitingCommandUntil = 0
                executeCommand(clean.lowercase(Locale.ROOT), clean)
            }
            now < conversationUntil -> {
                // Conversation mode: no wake word needed.
                executeCommand(clean.lowercase(Locale.ROOT), clean)
            }
            isClearCommand(clean) -> {
                // Outside window: only a very clear command phrase works
                // without wake (balances false triggers from background talk).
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

    override fun onPartialResult(hypothesis: String?) {
        if (hypothesis.isNullOrBlank() || ttsActive || processor.isSpeaking) return
        if (System.currentTimeMillis() < ignoreResultsUntil) return
        try {
            val partial = JSONObject(hypothesis).optString("partial").trim()
            if (partial.length >= 3 && afterWake(partial) != null) {
                setStatus("👂 सुन रहा हूँ: “$partial”")
            }
        } catch (e: Exception) {}
    }

    override fun onResult(hypothesis: String?) {
        if (hypothesis.isNullOrBlank()) return
        try {
            onHeardText(JSONObject(hypothesis).optString("text"))
        } catch (e: Exception) {}
    }

    override fun onFinalResult(hypothesis: String?) = onResult(hypothesis)

    override fun onError(exception: Exception?) {
        val msg = exception?.message ?: "unknown"
        setStatus("⚠️ सुनने में दिक्कत: $msg — फिर से चालू करने की कोशिश कर रहा हूँ")
        processor.speak("सुनने में दिक्कत आ गई है। App खोलकर दोस्त को बंद करके फिर चालू कीजिए")
        // One restart attempt after a pause; not a rapid loop.
        handler.postDelayed({
            if (!destroyed) {
                try { speechService?.stop() } catch (e: Exception) {}
                speechService = null
                startListening()
            }
        }, 5000)
    }

    override fun onTimeout() {
        setStatus("🎧 सुन रहा हूँ — “Hey दोस्त” बोलकर काम बोलिए")
    }

    companion object {
        const val ACTION_STOP = "com.manish.dost.STOP"
        const val ACTION_STATUS = "com.manish.dost.STATUS"
        const val EXTRA_STATUS = "status"
        const val EXTRA_CONTINUOUS = "continuous"
        @Volatile var lastStatus: String =
            "⏹ दोस्त बंद है — चालू करने के लिए बीच वाला गोला दबाइए"
        private const val NOTIFICATION_ID = 1001
        private const val COOLDOWN_MS = 1100L   // silence after TTS ends
        private const val ECHO_GRACE_MS = 700L  // discard buffered echo results
    }
}
