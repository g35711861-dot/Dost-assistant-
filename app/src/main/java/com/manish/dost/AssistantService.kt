package com.manish.dost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import java.util.Locale

class AssistantService : Service(), RecognitionListener {
    private var recognizer: SpeechRecognizer? = null
    private lateinit var processor: CommandProcessor
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    private var destroyed = false
    private var consecutiveErrors = 0
    private var lastHandledText = ""
    private var lastHandledAt = 0L
    private var partialHandled = false
    private val restartRunnable = Runnable { startListening() }

    override fun onCreate() {
        super.onCreate()
        processor = CommandProcessor(this)
        startForeground(NOTIFICATION_ID, buildNotification("सुन रहा हूँ — बोलिए"))
        setStatus("🎧 सुन रहा हूँ… बोलिए: flashlight on करो")
        processor.speak("दोस्त चालू हो गया, बोलिए")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startListening(); return START_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        destroyed = true; listening = false
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (e: Exception) {}
        recognizer?.destroy(); processor.shutdown()
        setStatus("⏹ दोस्त बंद है — बीच वाले गोले को दबाकर चालू करें")
        super.onDestroy()
    }

    private fun setStatus(text: String) {
        lastStatus = text
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName).putExtra(EXTRA_STATUS, text))
        try {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(text))
        } catch (e: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        val channelId = "dost_listening"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "दोस्त सुन रहा है", NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId)
            .setContentTitle("दोस्त Assistant").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "बंद करो", stop)
            .setOngoing(true).build()
    }

    private fun newRecognizer() {
        try { recognizer?.destroy() } catch (e: Exception) {}
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(this)
        }
    }

    private fun startListening() {
        if (destroyed || listening) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("⚠️ इस phone में voice recognition उपलब्ध नहीं है")
            processor.speak("इस phone में voice recognition उपलब्ध नहीं है"); return
        }
        if (recognizer == null) newRecognizer()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            // Longer windows so a normal pause does not kill the session / flicker the mic.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 4000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 8000L)
        }
        try {
            partialHandled = false; listening = true
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            listening = false; newRecognizer(); scheduleRestart(3000)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private fun hasWake(lower: String) = listOf(
        "दोस्त", "दोस्तो", "dost", "dosto", "दोस्ता", "हे दोस्त", "hey dost", "hello dost", "हेलो दोस्त"
    ).any { lower.contains(it) }

    private fun stripWake(lower: String): String {
        var s = lower
        for (w in listOf("hey dost", "hello dost", "हे दोस्त", "हेलो दोस्त", "दोस्तो", "दोस्त", "dosto", "dost", "hey", "हे"))
            s = s.replace(w, " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /** Returns true if handled. Commands work with OR without wake word (manually started). */
    private fun onHeard(text: String): Boolean {
        val clean = text.trim(); if (clean.isBlank()) return false
        val now = System.currentTimeMillis()
        if (clean.lowercase(Locale.ROOT) == lastHandledText && now - lastHandledAt < 5000) return true
        setStatus("👂 सुना: “$clean”")
        Toast.makeText(this, "सुना: $clean", Toast.LENGTH_SHORT).show()
        val lower = clean.lowercase(Locale.ROOT)
        val rest = stripWake(lower)
        if (hasWake(lower) && rest.length < 3) {
            lastHandledText = lower; lastHandledAt = now
            processor.speak("हाँ मनीष, बोलिए"); setStatus("🎧 हाँ, बोलिए…"); return true
        }
        val handled = processor.handle(clean)
        if (handled) { lastHandledText = lower; lastHandledAt = now; return true }
        if (hasWake(lower)) {
            lastHandledText = lower; lastHandledAt = now
            processor.speak("समझ नहीं आया। Flashlight, phone lock, call या app खोलने को बोलिए")
            setStatus("❓ समझ नहीं आया: “$clean”")
            return true
        }
        setStatus("🎧 सुन रहा हूँ… (सुना था: “$clean”)")
        return false
    }

    override fun onResults(results: Bundle?) {
        listening = false; consecutiveErrors = 0
        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        var handled = partialHandled
        if (!handled && texts != null) {
            for (t in texts) { if (onHeard(t)) { handled = true; break } }
        }
        // Wait while TTS speaks so the mic does not hear its own reply.
        scheduleRestart(if (handled) 3500 else 1200)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        if (partialHandled) return
        val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
        val t = texts.firstOrNull()?.trim().orEmpty()
        if (t.length >= 4) setStatus("👂 सुन रहा हूँ: “$t”")
        // Act early only on a clear wake+command partial.
        val lower = t.lowercase(Locale.ROOT)
        if (hasWake(lower) && stripWake(lower).length >= 4) {
            if (onHeard(t)) {
                partialHandled = true
                try { recognizer?.cancel() } catch (e: Exception) {}
                listening = false; scheduleRestart(3500)
            }
        }
    }

    override fun onError(error: Int) {
        listening = false
        if (partialHandled) { scheduleRestart(3500); return }
        consecutiveErrors++
        val base = when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                setStatus("⚠️ Mic permission नहीं है — app में permission दो"); 8000L
            }
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                newRecognizer(); 3000L
            }
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
            SpeechRecognizer.ERROR_SERVER -> {
                setStatus("⚠️ Network धीमा है, फिर कोशिश कर रहा हूँ…"); 5000L
            }
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 2500L
            else -> 3000L
        }
        // Backoff grows with repeated errors (max ~15s) — no rapid mic flicker.
        val delay = minOf(base + (consecutiveErrors - 1) * 1500L, 15000L)
        scheduleRestart(delay)
    }

    override fun onReadyForSpeech(params: Bundle?) { setStatus("🎧 सुन रहा हूँ… बोलिए") }
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    companion object {
        const val ACTION_STOP = "com.manish.dost.STOP"
        const val ACTION_STATUS = "com.manish.dost.STATUS"
        const val EXTRA_STATUS = "status"
        @Volatile var lastStatus: String = "⏹ दोस्त बंद है — बीच वाले गोले को दबाकर चालू करें"
        private const val NOTIFICATION_ID = 1001
    }
}
