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
import java.util.Locale

/**
 * Foreground service that keeps listening for "Hey दोस्त" using Android's
 * SpeechRecognizer in a restart loop.
 *
 * Honest limits: SpeechRecognizer is not a true always-on wake-word engine.
 * On many phones it beeps, needs internet for Hindi, and Android may stop it
 * when the screen is off or battery optimization is on. It works best with
 * the screen on / app recently used. See README.
 */
class AssistantService : Service(), RecognitionListener {

    private var recognizer: SpeechRecognizer? = null
    private lateinit var processor: CommandProcessor
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    private var destroyed = false

    override fun onCreate() {
        super.onCreate()
        processor = CommandProcessor(this)
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startListening()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        listening = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        processor.shutdown()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val channelId = "dost_listening"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "दोस्त सुन रहा है", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, channelId)
            .setContentTitle("दोस्त Assistant")
            .setContentText("“Hey दोस्त” बोलिए, मैं सुन रहा हूँ")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "बंद करो", stop)
            .setOngoing(true)
            .build()
    }

    private fun startListening() {
        if (destroyed || listening) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            processor.speak("इस phone में voice recognition उपलब्ध नहीं है")
            return
        }
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(this)
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        try {
            listening = true
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            listening = false
            scheduleRestart(1500)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed) return
        handler.postDelayed({ startListening() }, delayMs)
    }

    private fun onHeard(text: String) {
        val lower = text.lowercase(Locale.ROOT)
        val hasWake = lower.contains("दोस्त") || lower.contains("dost")
        if (!hasWake) return
        val handled = processor.handle(text)
        if (!handled) {
            // Wake phrase heard but no command yet: prompt once.
            if (lower.replace("hey", "").replace("हे", "").replace("दोस्त", "")
                    .replace("dost", "").trim().length < 3) {
                processor.speak("हाँ, बोलिए")
            } else {
                processor.speak("समझ नहीं आया। Flashlight, phone lock, call या app खोलने को बोलिए")
            }
        }
    }

    override fun onResults(results: Bundle?) {
        listening = false
        val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        texts?.firstOrNull()?.let { onHeard(it) }
        scheduleRestart(400)
    }

    override fun onPartialResults(partialResults: Bundle?) {
        // Wait for final results to avoid acting twice.
    }

    override fun onError(error: Int) {
        listening = false
        val delay = when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 5000L
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
            else -> 700L
        }
        scheduleRestart(delay)
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    companion object {
        const val ACTION_STOP = "com.manish.dost.STOP"
        private const val NOTIFICATION_ID = 1001
    }
}
