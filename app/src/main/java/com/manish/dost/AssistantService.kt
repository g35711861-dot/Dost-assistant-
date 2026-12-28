package com.manish.dost

import android.Manifest
import android.app.AlarmManager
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
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.sqrt

/**
 * JARVIS v5.3 — dual Hindi+English recognizers, ONE continuous
 * mic stream, never toggles, clear blue/green/orange/grey states.
 *
 * Manish (27 Dec 2026): "अगर मैं नहीं बोलता हूँ तो शांत रहने दो, मैं बोलता
 * हूँ तो उसे सुनने दो" + code word only: "Hey Jarvis" (hey दोस्त also
 * works) — only then listen actively.
 *
 * How: a single AudioRecord thread runs forever feeding one Vosk
 * recognizer. There is NO Google SpeechRecognizer restart loop anymore
 * (that was the mic on/off cycling). Silence = quiet: no beep, no
 * prompt, overlay dim/calm. Voice activity (RMS energy) lights the
 * overlay only while Manish actually speaks. Before the wake word,
 * background speech is ignored. After wake, conversation mode: every
 * utterance is a command until "सो जाओ".
 *
 * Command accuracy without mic cycling: the utterance audio captured
 * from this same stream is transcribed by the free Gemini brain (if
 * Manish saved his free key) — Hindi+English far better than small
 * Vosk (WhatsApp vs YouTube). No key / offline / low-risk command ->
 * Vosk text is used directly. While JARVIS speaks, audio is discarded
 * (stream keeps running, mic indicator steady) so no self-echo.
 *
 * v5.6 HEARING ROOT FIX: Vosk small-model command text was the
 * bottleneck ("कुछ बोलता हूँ कुछ समझता है"). Now Vosk grammar is
 * only for wake word + चुप रहो interrupt, and Vosk free text is
 * only wake+command detection / offline fallback. After wake, the
 * mic is handed to Android's Google SpeechRecognizer online hi-IN
 * (cloud ASR, free, no key) in auto-restarting sessions for the
 * whole conversation. If Google fails (background/screen-off/
 * network), hearing falls back to Vosk+Gemini and the reason is
 * logged in Settings diagnostics. During TTS the mic returns to
 * Vosk grammar so "चुप रहो" barge-in still works and JARVIS never
 * hears itself through the cloud recognizer.
 */
class AssistantService : Service() {
    private var model: Model? = null
    @Volatile private var modelEn: Model? = null
    @Volatile private var modelEnLoading = false
    @Volatile private var lastPartialAt = 0L
    @Volatile private var maxRmsRecent = 0.0
    @Volatile private var streamStartedAt = 0L
    @Volatile private var wakeHintShown = false
    @Volatile private var lastFrameAt = 0L
    private lateinit var processor: CommandProcessor
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var destroyed = false
    @Volatile private var conversationMode = false
    @Volatile private var conversationUntil = 0L // green state >=20 s
    @Volatile private var ttsActive = false
    @Volatile private var ignoreUntil = 0L
    @Volatile private var busy = false // transcribing / executing one task
    private var lastCommandText = ""
    private var lastCommandAt = 0L
    private var overlay: DostOverlay? = null
    @Volatile private var modelLoading = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var unlockReceiver: BroadcastReceiver? = null

    // Continuous audio thread state
    @Volatile private var audioThread: Thread? = null
    @Volatile private var lastAudioAt = 0L
    @Volatile private var lastEnergyAt = 0L
    @Volatile private var audioSource = MediaRecorder.AudioSource.MIC
    @Volatile private var speakingNow = false // VAD: Manish's voice present
    @Volatile private var streamGeneration = 0
    @Volatile private var micTestUntil = 0L
    @Volatile private var micTestMaxRms = 0.0
    @Volatile private var micTestSumRms = 0.0
    @Volatile private var micTestChunks = 0

    // ---- v5.6 Google online command hearing ----
    private var googleRecognizer: SpeechRecognizer? = null
    @Volatile private var googleActive = false // Google owns the mic
    @Volatile private var googleSessionAt = 0L
    @Volatile private var googleFailStreak = 0
    @Volatile private var googleFallbackUntil = 0L
    @Volatile private var googleBeepMuted = false
    @Volatile private var googleSegmentSeen = false
    private var contactHintsCache: ArrayList<String>? = null
    private var contactHintsAt = 0L
    private val googleRestartCheck: Runnable = Runnable {
        if (!destroyed && conversationMode && !busy && !ttsActive &&
            !processor.isSpeaking && !processor.isAnswering)
            maybeStartGoogle()
    }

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
            busy = false
            overlay?.state = if (conversationMode) DostOverlay.State.LISTENING
                else DostOverlay.State.CALM
            if (conversationMode &&
                System.currentTimeMillis() > conversationUntil)
                conversationMode = false
            overlay?.state = if (conversationMode) DostOverlay.State.LISTENING
                else DostOverlay.State.CALM
            setStatus(if (conversationMode)
                "🟢 अब बोलो, सुन रहा हूँ"
                else "🔵 Hey Jarvis बोलो — मैं code word का इंतज़ार कर रहा हूँ")
            // v5.6: conversation continues on Google online hearing;
            // otherwise Vosk wake-wait owns the mic.
            if (conversationMode) maybeStartGoogle() else ensureListening()
        }
    }
    private val speechWatchdog: Runnable = Runnable {
        if (!destroyed && ttsActive) onSpeechFinished()
    }

    @Volatile private var lastWakeToneAt = 0L

    /** Wake heard. Partial wake: soft tone + vibration + green.
     *  Wake ALONE (no command in same utterance): friendly spoken
     *  greeting with saved name, then green listening for question.
     *  Wake+command together: task directly, no greeting delay.
     *  Greeting never repeats between follow-up commands. */
    private fun wakeSignal(greet: Boolean = false) {
        wakeCount++
        conversationMode = true
        conversationUntil = System.currentTimeMillis() + 30000
        overlay?.state = DostOverlay.State.LISTENING
        setStatus("🟢 अब बोलो, सुन रहा हूँ")
        val nowTone = System.currentTimeMillis()
        if (nowTone - lastWakeToneAt < 2500 && !greet) return
        lastWakeToneAt = nowTone
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            handler.postDelayed({ try { tg.release() } catch (e: Exception) {} }, 400)
        } catch (e: Exception) {}
        try {
            val vib = getSystemService(Vibrator::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                vib?.vibrate(VibrationEffect.createOneShot(70,
                    VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(70)
            }
        } catch (e: Exception) {}
        if (greet && !processor.isSpeaking) {
            val name = getSharedPreferences("dost_profile", Context.MODE_PRIVATE)
                .getString("user_name", null)?.trim()
                ?.takeIf { it.isNotBlank() } ?: "Manish"
            // Echo-safe: TTS strict-interrupt + echo filter + cooldown
            // already prevent greeting becoming a command.
            processor.speak("हाँ $name, बोलो, क्या बोलना चाहते हो?")
            conversationUntil = System.currentTimeMillis() + 40000
        }
    }

    private fun onSpeechStart() {
        // Mark TTS active first so no queued recognizer callback can start
        // another listening session while the assistant is speaking.
        ttsActive = true
        ignoreUntil = Long.MAX_VALUE / 2
        handler.removeCallbacks(googleRestartCheck)
        handler.removeCallbacks(resumeRunnable)
        // Interrupt the local AudioRecord thread immediately; this is safe
        // from the TTS callback thread and prevents it sampling speaker echo.
        stopVoskStream()

        val stopCapture = Runnable {
            // Half-duplex audio: release Google before TTS output.
            // Restart the appropriate listener only after the TTS cooldown.
            stopGoogle(restartVosk = false)
            overlay?.state = DostOverlay.State.SPEAKING
            setStatus("🟠 Jarvis बोल रहा है — जवाब पूरा होने तक mic शांत रहेगा")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopCapture.run()
        } else {
            handler.post(stopCapture)
        }

        handler.removeCallbacks(speechWatchdog)
        handler.postDelayed(speechWatchdog, 30000)
    }

    private fun onSpeechFinished() {
        if (!ttsActive) return
        ttsActive = false
        handler.removeCallbacks(speechWatchdog)
        // Cooldown + echo grace: keep both capture engines stopped until resumeRunnable restarts the correct one.
        ignoreUntil = System.currentTimeMillis() + COOLDOWN_MS + ECHO_GRACE_MS
        if (conversationMode)
            conversationUntil = System.currentTimeMillis() + 25000
        handler.removeCallbacks(resumeRunnable)
        handler.postDelayed(resumeRunnable, COOLDOWN_MS + ECHO_GRACE_MS)
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        // v5.3 state recovery: never inherit stuck paused/stopped/
        // speaking/busy state across an update or restart.
        conversationMode = false; busy = false; ttsActive = false
        ignoreUntil = 0L; lastHeard = ""; micError = ""
        migrateAlwaysOn(this)
        scheduleKeeper(this)
        processor = CommandProcessor(this)
        processor.onSpeechStart = { onSpeechStart() }
        processor.onSpeechFinished = { handler.post { onSpeechFinished() } }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, buildNotification("JARVIS शांत है"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else startForeground(NOTIFICATION_ID, buildNotification("JARVIS शांत है"))
        } catch (e: Exception) {
            try { startForeground(NOTIFICATION_ID, buildNotification("JARVIS शांत है")) }
            catch (e2: Exception) {}
        }
        overlay = DostOverlay(this)
        overlay?.state = DostOverlay.State.CALM
        overlay?.show()
        registerUnlockReceiver()
        handler.postDelayed(watchdog, 20000)
        try {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:listening")
            wakeLock?.setReferenceCounted(false)
            wakeLock?.acquire()
        } catch (e: Exception) {}
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            setStatus("⚠️ Mic permission नहीं है — app में button 1 से permission दो")
            overlay?.state = DostOverlay.State.OFF
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) setStatus("⏳ JARVIS तैयार हो रहा है…")
        loadModel()
        loadEnModel()
    }

    /** v5.3: English model for wake "Hey Jarvis" + English commands,
     *  fed from the same mic stream as the Hindi recognizer. */
    private fun loadEnModel(attempt: Int = 0) {
        if (destroyed || modelEn != null || modelEnLoading) return
        modelEnLoading = true
        StorageService.unpack(this, "model-en", "model-en-unpacked",
            { unpacked: Model ->
                modelEnLoading = false; modelEn = unpacked; enModelReady = true
                if (!destroyed) ensureListening()
                setStatus(lastStatus)
            },
            { exception: IOException ->
                modelEnLoading = false
                if (attempt == 0) {
                    try { File(filesDir, "model-en-unpacked").deleteRecursively() }
                    catch (e: Exception) {}
                    handler.postDelayed({ loadEnModel(1) }, 500)
                } else Thread {
                    try {
                        val dest = File(filesDir, "model-en-copy")
                        if (!File(dest, "am/final.mdl").exists()) {
                            dest.deleteRecursively(); dest.mkdirs()
                            copyAssetDir("model-en", dest)
                        }
                        val m = Model(dest.absolutePath)
                        handler.post { modelEn = m; enModelReady = true
                                if (!destroyed) ensureListening() }
                    } catch (e: Exception) {
                        handler.post {
                            micError = "English voice model: ${e.message} (Hindi से सुनना चालू है)"
                            lastError = micError
                            handler.postDelayed({ loadEnModel(0) }, 15000)
                        }
                    }
                }.start()
            })
    }

    private fun loadModel(attempt: Int = 0) {
        if (destroyed || model != null || modelLoading) return
        modelLoading = true
        StorageService.unpack(this, "model-hi", "model",
            { unpacked: Model ->
                modelLoading = false; model = unpacked; modelReady = true; micError = "" 
                if (!destroyed) startAudioStream(greet = false)
            },
            { exception: IOException ->
                modelLoading = false
                when (attempt) {
                    0 -> {
                        try { File(filesDir, "model").deleteRecursively() } catch (e: Exception) {}
                        handler.postDelayed({ loadModel(1) }, 500)
                    }
                    1 -> Thread {
                        try {
                            val dest = File(filesDir, "model-hi-copy")
                            if (!File(dest, "am/final.mdl").exists()) {
                                dest.deleteRecursively(); dest.mkdirs()
                                copyAssetDir("model-hi", dest)
                            }
                            val m = Model(dest.absolutePath)
                            handler.post { model = m; modelReady = true; if (!destroyed) startAudioStream(greet = false) }
                        } catch (e: Exception) {
                            handler.post {
                                micError = "Voice model: ${e.message}"; lastError = micError
                                setStatus("⚠️ Voice model तैयार नहीं हो पाया: ${e.message} — 10 second में फिर कोशिश")
                                overlay?.state = DostOverlay.State.OFF
                                handler.postDelayed({ loadModel(0) }, 10000)
                            }
                        }
                    }.start()
                    else -> { micError = "Voice model: ${exception.message}"
                        setStatus("⚠️ Voice model तैयार नहीं हो पाया: ${exception.message}")
                        handler.postDelayed({ loadModel(0) }, 10000) }
                }
            })
    }

    private fun copyAssetDir(assetPath: String, dest: File) {
        val children = assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            assets.open(assetPath).use { input -> dest.outputStream().use { input.copyTo(it) } }
            return
        }
        dest.mkdirs()
        for (child in children) copyAssetDir("$assetPath/$child", File(dest, child))
    }

    private fun registerUnlockReceiver() {
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    if (!destroyed) ensureListening()
                }
            }
            unlockReceiver = receiver
            registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON)
                // v5.1: screen OFF must NOT stop wake listening.
                addAction(Intent.ACTION_SCREEN_OFF)
            })
        } catch (e: Exception) {}
    }

    private fun ensureListening() {
        if (destroyed) return
        try { if (wakeLock?.isHeld != true) wakeLock?.acquire() } catch (e: Exception) {}
        overlay?.show()
        if (googleActive) return // Google owns the mic right now
        if (modelEn == null) loadEnModel()
        if (model == null) loadModel()
        if ((model != null || modelEn != null) &&
            (audioThread == null || audioThread?.isAlive != true))
            startAudioStream(greet = false)
    }

    private fun watchdogTick() {
        try { if (wakeLock?.isHeld != true) wakeLock?.acquire() } catch (e: Exception) {}
        scheduleKeeper(this)
        overlay?.show()
        val now = System.currentTimeMillis()
        when {
            model == null -> if (!modelLoading) loadModel()
            audioThread == null || audioThread?.isAlive != true -> startAudioStream(greet = false)
            // Stream produced no audio for 3+ min: mic may have been
            // reclaimed by the phone. Restart the ONE stream quietly.
            lastAudioAt > 0 && now - lastAudioAt > 10000 && !ttsActive -> {
                streamGeneration++; audioThread?.interrupt(); audioThread = null
                startAudioStream(greet = false)
            }
            // Mic muted by OEM: frames arrive but near-zero energy.
            // v5.4: judge by MAX rms in the last window (tiny noise
            // rms>3 used to block rotation forever on vivo).
            audioThread?.isAlive == true && streamStartedAt > 0 &&
                now - streamStartedAt > 25000 && maxRmsRecent < 20.0 &&
                !ttsActive -> {
                audioSource = nextAudioSource(audioSource)
                lastEnergyAt = now; maxRmsRecent = 0.0
                micError = "Mic से आवाज़ नहीं आ रही — दूसरा mic mode (${sourceName(audioSource)}) चालू किया"
                lastError = micError
                setStatus("⚠️ $micError")
                streamGeneration++; audioThread?.interrupt(); audioThread = null
                startAudioStream(greet = false)
            }
        }
        // v5.6: stuck Google session (no callback 25 s) -> restart it;
        // live conversation without Google -> hand mic over again.
        if (googleActive && googleSessionAt > 0 && now - googleSessionAt > 25000 &&
            !ttsActive) {
            lastGoogleError = "Google session अटका — फिर शुरू किया"
            stopGoogle(restartVosk = false)
            handler.postDelayed({ maybeStartGoogle() }, 600)
        } else if (!googleActive && conversationMode && !busy && !ttsActive &&
            !processor.isSpeaking && now <= conversationUntil) {
            maybeStartGoogle()
        }
        if (!wakeHintShown && audioThread?.isAlive == true &&
            streamStartedAt > 0 && now - streamStartedAt > 90000 &&
            wakeCount == 0 && lastPartialAt == 0L) {
            wakeHintShown = true
            setStatus("🎤 Hey Jarvis सुनाई नहीं दे रहा — बड़ा mic button दबाकर बोलो")
        }
        maxRmsRecent = 0.0
        updateDiag()
        setStatus(lastStatus)
    }

    private fun updateDiag() {
        val perm = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        diagLine = "📡 Service: ${if (isRunning) "चालू ✅" else "बंद ❌"}" +
            " • Mic permission: ${if (perm) "✅" else "❌"}" +
            "\n🎤 Mic frames: $framesPerSec/sec • mode: $micSourceName" +
            " • level: $micLevel%" +
            "\n🧠 Hindi model: ${if (modelReady) "तैयार ✅" else "तैयार नहीं ⏳"}" +
            " • English model: ${if (enModelReady) "तैयार ✅" else "तैयार नहीं ⏳"}" +
            "\n👂 आखिरी सुना: ${lastHeard.ifBlank { "अभी कुछ नहीं" }}" +
            "\n🎧 सुनने वाला engine: $lastEngine" +
            (if (lastAlternatives.isNotBlank())
                "\n🔀 Google alternatives: $lastAlternatives" else "") +
            (if (lastGoogleError.isNotBlank())
                "\n⚠️ Google आखिरी error: $lastGoogleError" else "") +
            "\n🔔 Wake कितनी बार सुना: $wakeCount" +
            (if (lastError.isNotBlank()) "\n⚠️ आखिरी गलती: $lastError" else "") +
            (if (micError.isNotBlank() && micError != lastError)
                "\n⚠️ $micError" else "")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // v5.1: listening is always ON. Even a stop request only
        // quiets conversation; "Hey Jarvis" wakes it again. The
        // service itself is never stopped by a tap.
        if (intent?.action == ACTION_STOP) {
            // v5.2 FULL STOP (button/notification): silence TTS at once
            // and stay stopped until Manish taps चालू करो. Keeper/boot
            // respect listening_enabled=false, so it will not restart.
            setListeningEnabled(this, false)
            conversationMode = false; busy = false
            stopGoogle(restartVosk = false)
            processor.stopSpeaking()
            streamGeneration++; audioThread?.interrupt(); audioThread = null
            overlay?.state = DostOverlay.State.OFF; overlay?.hide()
            setStatus("⏹ JARVIS बंद है — चालू करने के लिए app में हरा “चालू करो” button दबाओ")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_START) {
            setListeningEnabled(this, true)
            ensureListening()
            setStatus("🟢 JARVIS चालू है — “Hey Jarvis” बोलो")
            return START_STICKY
        }
        if (intent?.action == ACTION_SPEAK_TEST) {
            processor.speak("हैलो दोस्त, मैं JARVIS हूँ। मेरी आवाज़ आ रही है, speaker ठीक है")
            setStatus("🔊 आवाज़ test: JARVIS बोल रहा है — सुनाई दे तो speaker ठीक है")
            return START_STICKY
        }
        if (intent?.action == ACTION_PAUSE) {
            conversationMode = false
            setStatus("🔵 Hey Jarvis बोलो — मैं code word का इंतज़ार कर रहा हूँ")
            overlay?.state = DostOverlay.State.CALM
            return START_STICKY
        }
        if (intent?.action == ACTION_MIC_TEST) {
            micTestMaxRms = 0.0; micTestSumRms = 0.0; micTestChunks = 0
            micTestUntil = System.currentTimeMillis() + 5000
            ensureListening()
            setStatus("🎤 आवाज़ test चल रहा है — 5 second कुछ बोलो…")
            handler.postDelayed({ finishMicTest() }, 5200)
            return START_STICKY
        }
        if (intent?.action == ACTION_COMMAND) {
            // Tap-to-talk (Google recognizer) / typed command from app:
            // reliable fallback that always reaches the processor.
            val cmd = intent.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
            if (cmd.isNotBlank()) {
                conversationMode = true
                conversationUntil = System.currentTimeMillis() + 30000
                lastEngine = "Tap/Type (app से)"
                lastHeard = cmd; broadcastLevel()
                handler.removeCallbacks(googleRestartCheck)
                handler.postDelayed(googleRestartCheck, 1200)
                val rest = afterWake(cmd)
                handleCommandText(
                    if (rest != null && rest.length >= 3) rest
                    else cmd.lowercase(Locale.ROOT), cmd, ByteArray(0),
                    wakeInAudio = rest != null)
            }
            ensureListening()
            return START_STICKY
        }
        if (intent?.action == ACTION_WAKE) {
            wakeSignal(greet = true)
            ensureListening()
            return START_STICKY
        }
        ensureListening()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!isListeningEnabled(this)) { super.onTaskRemoved(rootIntent); return }
        // Swipe-away must not kill wake listening.
        scheduleRestart(this, 3000)
        try { startForegroundService(Intent(this, AssistantService::class.java)) }
        catch (e: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        destroyed = true
        stopGoogle(restartVosk = false)
        handler.removeCallbacksAndMessages(null)
        audioThread?.interrupt(); audioThread = null
        try { model?.close() } catch (e: Exception) {}
        try { modelEn?.close() } catch (e: Exception) {}
        try { wakeLock?.release() } catch (e: Exception) {}
        wakeLock = null
        try { unlockReceiver?.let { unregisterReceiver(it) } } catch (e: Exception) {}
        overlay?.state = DostOverlay.State.OFF
        overlay?.hide(); overlay = null
        processor.shutdown()
        if (isListeningEnabled(this)) {
            scheduleRestart(this, 10000)
            setStatus("🔄 JARVIS खुद फिर चालू हो रहा है — Hey Jarvis के लिए तैयार", notify = false)
        } else {
            setStatus("⏹ JARVIS बंद है — चालू करने के लिए app में हरा “चालू करो” button दबाओ", notify = false)
        }
        super.onDestroy()
    }

    private fun finishMicTest() {
        if (destroyed) return
        val avg = if (micTestChunks > 0) micTestSumRms / micTestChunks else 0.0
        val heard = lastHeard.ifBlank { "कुछ नहीं" }
        val msg = when {
            micTestChunks == 0 -> "दोस्त, mic से कोई आवाज़ नहीं आई। Mic permission और battery setting check करो"
            micTestMaxRms < 120 -> "दोस्त, आवाज़ बहुत धीमी आ रही है, level ${micTestMaxRms.toInt()} है। Phone के पास बोलो"
            else -> "दोस्त, आवाज़ आ रही है। Level ${micTestMaxRms.toInt()} तक गया। आखिरी सुना: $heard"
        }
        setStatus("🎤 Test result: $msg (औसत level ${avg.toInt()}, mic mode ${sourceName(audioSource)})")
        processor.speak(msg)
    }

    private fun nextAudioSource(cur: Int): Int = when (cur) {
        MediaRecorder.AudioSource.MIC -> MediaRecorder.AudioSource.VOICE_RECOGNITION
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.CAMCORDER
        MediaRecorder.AudioSource.CAMCORDER -> 9 // UNPROCESSED
        else -> MediaRecorder.AudioSource.MIC
    }

    private fun sourceName(src: Int): String = when (src) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        9 -> "UNPROCESSED"
        else -> "mode $src"
    }

    /**
     * THE one continuous stream. AudioRecord is opened once and read
     * forever; it is never stopped/restarted per utterance, so the mic
     * indicator never cycles. VAD (RMS energy) only changes the overlay
     * glow; silence stays quiet. Vosk endpointing gives utterances.
     */
    /**
     * v5.3 THE one continuous stream, strongest hearing:
     * - ONE AudioRecord, frames fed to BOTH Hindi and English Vosk
     *   recognizers. NO VAD gating: recognizers get every frame, so
     *   speech can never be gated out. VAD only drives utterance
     *   capture + overlay glow.
     * - AcousticEchoCanceler + NoiseSuppressor + hardware AGC on the
     *   record session when the phone offers them.
     * - While JARVIS speaks, ONLY strict interrupt words
     *   (चुप रहो/रुक जाओ/stop) are acted on; every other recognized
     *   text is discarded, and echo-overlap text is always dropped.
     *   His voice wins; JARVIS's own voice never becomes a command.
     * - Auto-calibration of the noise floor in the first 2 seconds.
     */
    private fun startAudioStream(greet: Boolean) {
        if (googleActive) return // mic handed to Google hearing
        if (model == null && modelEn == null) return
        if (audioThread?.isAlive == true) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            micError = "Mic permission नहीं है"
            recognizerState = "⚠️ Mic permission नहीं है"
            setStatus("⚠️ Mic permission नहीं है — app में button 1 से permission दो")
            overlay?.state = DostOverlay.State.OFF
            return
        }
        val generation = ++streamGeneration
        val thread = Thread {
            var record: AudioRecord? = null
            var recHi: Recognizer? = null
            var recEn: Recognizer? = null
            // v5.4 grammar-constrained WAKE recognizers: tiny vocab
            // ("hey jarvis"/"jarvis"/"hey dost" + [unk]) is far more
            // sensitive than free recognition for the wake phrase.
            var recWakeEn: Recognizer? = null
            var recWakeHi: Recognizer? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var hwAgc: AutomaticGainControl? = null
            try {
                // Recognizers are created in the loop as each model
                // becomes ready; stream never waits for both.
                val minBuf = AudioRecord.getMinBufferSize(16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                record = AudioRecord(audioSource,
                    16000, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 12800))
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    audioSource = nextAudioSource(audioSource)
                    micError = "Mic mode बदला: ${sourceName(audioSource)}"
                    handler.post {
                        setStatus("⚠️ Mic शुरू नहीं हुआ — दूसरा mic mode (${sourceName(audioSource)}) आज़मा रहा हूँ")
                        handler.postDelayed({ ensureListening() }, 800)
                    }
                    return@Thread
                }
                micSourceName = sourceName(audioSource); micError = ""
                record.startRecording()
                // Hardware echo/noise suppression on this session.
                try {
                    val sid = record.audioSessionId
                    if (AcousticEchoCanceler.isAvailable())
                        aec = AcousticEchoCanceler.create(sid)?.apply { enabled = true }
                    // v5.4: NoiseSuppressor + hardware AGC REMOVED —
                    // on vivo they can suppress/zero far-field speech
                    // so wake is never heard. AEC only; echo is also
                    // handled by strict-interrupt + echo filter.
                } catch (e: Exception) {}
                recognizerState = "🎧 Hindi" +
                    (if (modelEn != null) "+English" else "") +
                    " recognizer चालू" +
                    (if (aec != null) " • echo-canceler ON" else "")
                streamStartedAt = System.currentTimeMillis()
                lastAudioAt = streamStartedAt
                lastEnergyAt = lastAudioAt
                lastFrameAt = lastAudioAt
                handler.post {
                    overlay?.state = if (conversationMode) DostOverlay.State.LISTENING
                        else DostOverlay.State.CALM
                    setStatus(if (conversationMode) "🟢 अब बोलो, सुन रहा हूँ"
                        else "🔵 Hey Jarvis बोलो — मैं code word का इंतज़ार कर रहा हूँ")
                }
                val buffer = ByteArray(3200) // 100 ms of 16 kHz PCM16
                val utterance = ByteArrayOutputStream()
                val preRoll = ArrayDeque<ByteArray>()
                val prefs = getSharedPreferences("jarvis_always_on", Context.MODE_PRIVATE)
                var noiseFloor = prefs.getInt("calibrated_floor", 120)
                    .toDouble().coerceIn(50.0, 300.0)
                calibratedFloor = noiseFloor.toInt()
                // Auto-calibration: first 2 s measure ambient floor.
                val calibUntil = System.currentTimeMillis() + 2000
                val calibSamples = mutableListOf<Double>()
                var calibrated = false
                var silenceChunks = 0
                var readErrors = 0
                var peakSmooth = 1000.0
                var lastLevelBroadcast = 0L
                var lastVoiceAt = 0L
                var wakeSeenAt = 0L
                var pendingHi = ""
                var pendingEn = ""
                var wasDiscarding = false
                var frameCount = 0
                var frameWindowStart = System.currentTimeMillis()
                var frameWindowCount = 0

                fun partialOf(rec: Recognizer?): String = try {
                    if (rec == null) ""
                    else JSONObject(rec.partialResult).optString("partial").trim()
                } catch (e: Exception) { "" }
                fun resultOf(rec: Recognizer?): String = try {
                    if (rec == null) ""
                    else JSONObject(rec.result).optString("text").trim()
                } catch (e: Exception) { "" }
                fun finalOf(rec: Recognizer?): String = try {
                    if (rec == null) ""
                    else JSONObject(rec.finalResult).optString("text").trim()
                } catch (e: Exception) { "" }
                fun resetBoth() {
                    try { recHi?.reset() } catch (e: Exception) {}
                    try { recEn?.reset() } catch (e: Exception) {}
                    try { recWakeEn?.reset() } catch (e: Exception) {}
                    try { recWakeHi?.reset() } catch (e: Exception) {}
                    pendingHi = ""; pendingEn = ""
                }

                while (!destroyed && generation == streamGeneration &&
                    !Thread.currentThread().isInterrupted) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        readErrors++
                        if (readErrors > 50) {
                            audioSource = nextAudioSource(audioSource)
                            micError = "Mic read error — mode बदला: ${sourceName(audioSource)}"
                            handler.post {
                                setStatus("⚠️ Mic से data नहीं आ रहा — दूसरा mic mode (${sourceName(audioSource)}) चालू कर रहा हूँ")
                                handler.postDelayed({ ensureListening() }, 800)
                            }
                            break
                        }
                        Thread.sleep(20); continue
                    }
                    readErrors = 0
                    val now0 = System.currentTimeMillis()
                    lastAudioAt = now0; lastFrameAt = now0
                    frameCount++; frameWindowCount++
                    if (now0 - frameWindowStart >= 1000) {
                        framesPerSec = frameWindowCount
                        frameWindowCount = 0; frameWindowStart = now0
                    }
                    val rms = rmsOf(buffer, read)
                    if (rms > maxRmsRecent) maxRmsRecent = rms
                    if (rms > 3.0) lastEnergyAt = now0
                    micRms = rms
                    micLevel = (rms / 40.0).toInt().coerceIn(0, 100)
                    if (now0 < micTestUntil) {
                        if (rms > micTestMaxRms) micTestMaxRms = rms
                        micTestSumRms += rms; micTestChunks++
                    }
                    if (!calibrated) {
                        if (now0 < calibUntil) calibSamples.add(rms)
                        else {
                            calibrated = true
                            if (calibSamples.isNotEmpty()) {
                                val sorted = calibSamples.sorted()
                                val median = sorted[sorted.size / 2]
                                noiseFloor = (median * 1.3).coerceIn(50.0, 300.0)
                                calibratedFloor = noiseFloor.toInt()
                                try {
                                    prefs.edit().putInt("calibrated_floor",
                                        calibratedFloor).apply()
                                } catch (e: Exception) {}
                                // Calibration result only in Settings diag,
                                // never as long text on Home.
                            }
                        }
                    }
                    if (now0 - lastLevelBroadcast > 400) {
                        lastLevelBroadcast = now0
                        broadcastLevel()
                    }
                    // Gentle software gain for recognizers only (cap
                    // 3.5x; v5.2 10x amplified noise and deafened Vosk).
                    // Utterance capture keeps the ORIGINAL audio.
                    val peak = peakOf(buffer, read)
                    peakSmooth = maxOf(peak, peakSmooth * 0.92)
                    val gain = if (rms < 60.0 || rms > 2500.0) 1.0
                        else (9000.0 / maxOf(peakSmooth, 1.0)).coerceIn(1.0, 3.5)
                    val chunkRec = if (gain > 1.05) amplified(buffer, read, gain)
                        else buffer.copyOf(read)
                    val chunkRaw = buffer.copyOf(read)
                    if (rms < noiseFloor) noiseFloor = noiseFloor * 0.90 + rms * 0.10
                    else noiseFloor = noiseFloor * 0.995 + rms * 0.005
                    val voice = rms > maxOf(noiseFloor * 1.5, 130.0)
                    if (voice != speakingNow) {
                        speakingNow = voice
                        handler.post {
                            if (!ttsActive && !destroyed) overlay?.state = when {
                                voice -> DostOverlay.State.LISTENING
                                conversationMode -> DostOverlay.State.LISTENING
                                else -> DostOverlay.State.CALM
                            }
                        }
                    }
                    // Recognizers join as soon as their model loads.
                    if (recHi == null && model != null) {
                        try { recHi = Recognizer(model, 16000.0f) }
                        catch (e: Exception) { lastError = "Hindi recognizer: ${e.message}" }
                    }
                    if (recWakeHi == null && model != null) {
                        try {
                            recWakeHi = Recognizer(model, 16000.0f,
                                "[\"हे जार्विस\", \"हेलो जार्विस\", \"जार्विस\", " +
                                "\"हे दोस्त\", \"हेलो दोस्त\", \"दोस्त\", " +
                                "\"चुप रहो\", \"रुक जाओ\", \"[unk]\"]")
                        } catch (e: Exception) {
                            lastError = "Hindi wake recognizer: ${e.message}"
                            recWakeHi = null
                        }
                    }
                    if (recEn == null && modelEn != null) {
                        try {
                            recEn = Recognizer(modelEn, 16000.0f)
                            recognizerState = "🎧 Hindi+English recognizer चालू" +
                                (if (aec != null) " • echo-canceler ON" else "")
                        } catch (e: Exception) { lastError = "English recognizer: ${e.message}" }
                    }
                    if (recWakeEn == null && modelEn != null) {
                        try {
                            recWakeEn = Recognizer(modelEn, 16000.0f,
                                "[\"hey jarvis\", \"hello jarvis\", \"hi jarvis\", " +
                                "\"jarvis\", \"hey dost\", \"hello dost\", \"dost\", " +
                                "\"stop\", \"[unk]\"]")
                        } catch (e: Exception) {
                            lastError = "English wake recognizer: ${e.message}"
                            recWakeEn = null
                        }
                    }
                    // NO VAD GATING: both recognizers get every frame.
                    val epHi = try { recHi?.acceptWaveForm(chunkRec, chunkRec.size) ?: false }
                        catch (e: Exception) { false }
                    val epEn = try { recEn?.acceptWaveForm(chunkRec, chunkRec.size) ?: false }
                        catch (e: Exception) { false }
                    val epWakeEn = try { recWakeEn?.acceptWaveForm(chunkRec, chunkRec.size) ?: false }
                        catch (e: Exception) { false }
                    val epWakeHi = try { recWakeHi?.acceptWaveForm(chunkRec, chunkRec.size) ?: false }
                        catch (e: Exception) { false }
                    val now = System.currentTimeMillis()

                    // ---- While JARVIS speaks: strict interrupt only ----
                    if (ttsActive || processor.isSpeaking) {
                        wasDiscarding = true
                        val texts = mutableListOf<String>()
                        if (epHi) texts.add(resultOf(recHi)) else texts.add(partialOf(recHi))
                        if (recEn != null) {
                            if (epEn) texts.add(resultOf(recEn)) else texts.add(partialOf(recEn))
                        }
                        if (recWakeEn != null) {
                            if (epWakeEn) texts.add(resultOf(recWakeEn)) else texts.add(partialOf(recWakeEn))
                        }
                        if (recWakeHi != null) {
                            if (epWakeHi) texts.add(resultOf(recWakeHi)) else texts.add(partialOf(recWakeHi))
                        }
                        val hit = texts.firstOrNull {
                            it.isNotBlank() && isStrictInterrupt(it) && !isEchoStrong(it)
                        }
                        if (hit != null) {
                            resetBoth(); utterance.reset()
                            handler.post { interruptSpeech(hit, ByteArray(0), null) }
                        }
                        continue
                    }
                    // ---- Cooldown / busy: feed but discard results ----
                    if (now < ignoreUntil || busy) {
                        wasDiscarding = true
                        if (epHi) resultOf(recHi)
                        if (epEn) resultOf(recEn)
                        utterance.reset(); silenceChunks = 0
                        continue
                    }
                    if (wasDiscarding) {
                        wasDiscarding = false
                        resetBoth(); utterance.reset()
                    }
                    // ---- Normal listening ----
                    if (voice) {
                        silenceChunks = 0; lastVoiceAt = now
                        if (conversationMode) conversationUntil = now + 20000
                        if (utterance.size() == 0) {
                            for (pre in preRoll) utterance.write(pre)
                        }
                        utterance.write(chunkRaw)
                    } else {
                        silenceChunks++
                        if (utterance.size() in 1..960000) utterance.write(chunkRaw)
                    }
                    preRoll.addLast(chunkRaw)
                    while (preRoll.size > 12) preRoll.removeFirst() // 1.2 s

                    // v5.4 WAKE from grammar recognizers (most sensitive path)
                    if (!conversationMode) {
                        val wakeTexts = mutableListOf<String>()
                        if (recWakeEn != null) wakeTexts.add(
                            if (epWakeEn) resultOf(recWakeEn) else partialOf(recWakeEn))
                        if (recWakeHi != null) wakeTexts.add(
                            if (epWakeHi) resultOf(recWakeHi) else partialOf(recWakeHi))
                        val wakeHit = wakeTexts.firstOrNull {
                            it.isNotBlank() && afterWake(it) != null && !isEchoStrong(it)
                        }
                        if (wakeHit != null && now - wakeSeenAt > 3000) {
                            wakeSeenAt = now
                            lastHeard = wakeHit; lastPartialAt = now
                            broadcastLevel()
                            try { recWakeEn?.reset() } catch (e: Exception) {}
                            try { recWakeHi?.reset() } catch (e: Exception) {}
                            handler.post { wakeSignal() }
                        }
                    }
                    if (epHi) pendingHi = resultOf(recHi)
                    if (epEn) pendingEn = resultOf(recEn)
                    if (!epHi || !epEn) {
                        val pHi = if (epHi) pendingHi else partialOf(recHi)
                        val pEn = if (recEn == null) ""
                            else if (epEn) pendingEn else partialOf(recEn)
                        val bestPartial = listOf(pHi, pEn)
                            .filter { it.isNotBlank() && !isEchoStrong(it) }
                            .maxByOrNull { scoreText(it) } ?: ""
                        if (bestPartial.isNotBlank()) {
                            lastPartialAt = now
                            if (bestPartial != lastHeard) {
                                lastHeard = bestPartial; broadcastLevel()
                            }
                            if (afterWake(bestPartial) != null) {
                                wakeSeenAt = now
                                if (!conversationMode) {
                                    handler.post { wakeSignal() }
                                } else {
                                    conversationUntil = now + 20000
                                }
                            }
                        }
                    }
                    val bothDone = (recHi == null || epHi) &&
                        (recEn == null || epEn) && (epHi || epEn)
                    val silenceDone = silenceChunks >= 7 && lastVoiceAt > 0 &&
                        now - lastVoiceAt > 700 &&
                        (pendingHi.isNotBlank() || pendingEn.isNotBlank() ||
                            utterance.size() > 16000)
                    if (bothDone || silenceDone) {
                        if (pendingHi.isBlank()) pendingHi = finalOf(recHi)
                        if (pendingEn.isBlank() && recEn != null)
                            pendingEn = finalOf(recEn)
                        val candidates = listOf(pendingHi, pendingEn)
                            .filter { it.isNotBlank() && !isEchoStrong(it) }
                        val text = candidates.maxByOrNull { scoreText(it) } ?: ""
                        val audio = utterance.toByteArray()
                        utterance.reset(); silenceChunks = 0
                        resetBoth()
                        lastVoiceAt = 0L
                        if (text.isNotBlank()) {
                            lastHeard = text; broadcastLevel()
                            handler.post { onUtterance(text, audio) }
                        } else if (audio.size > 32000 &&
                            (conversationMode || now - wakeSeenAt < 15000) &&
                            geminiKey() != null) {
                            // Recognizers heard nothing usable but voice
                            // was captured: Gemini transcription decides.
                            handler.post {
                                if (!destroyed && !busy && !processor.isSpeaking)
                                    handleCommandText("", "", audio, false)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!destroyed) handler.post {
                    recognizerState = "⚠️ सुनने में दिक्कत: ${e.message}"
                    lastError = recognizerState
                    setStatus("⚠️ सुनने में दिक्कत (${e.message}) — खुद फिर चालू कर रहा हूँ")
                    overlay?.state = DostOverlay.State.OFF
                    handler.postDelayed({ ensureListening() }, 3000)
                }
            } finally {
                try { aec?.release() } catch (e: Exception) {}
                try { ns?.release() } catch (e: Exception) {}
                try { hwAgc?.release() } catch (e: Exception) {}
                try { record?.stop() } catch (e: Exception) {}
                try { record?.release() } catch (e: Exception) {}
                try { recHi?.close() } catch (e: Exception) {}
                try { recEn?.close() } catch (e: Exception) {}
                try { recWakeEn?.close() } catch (e: Exception) {}
                try { recWakeHi?.close() } catch (e: Exception) {}
                if (audioThread === Thread.currentThread()) audioThread = null
            }
        }
        thread.isDaemon = true
        audioThread = thread
        thread.start()
    }

    private fun rmsOf(buffer: ByteArray, read: Int): Double {
        var sum = 0.0; var count = 0
        var i = 0
        while (i + 1 < read) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val signed = if (sample > 32767) sample - 65536 else sample
            sum += signed.toDouble() * signed; count++
            i += 2
        }
        return if (count == 0) 0.0 else sqrt(sum / count)
    }

    private fun peakOf(buffer: ByteArray, read: Int): Double {
        var peak = 0; var i = 0
        while (i + 1 < read) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val signed = if (sample > 32767) sample - 65536 else sample
            if (kotlin.math.abs(signed) > peak) peak = kotlin.math.abs(signed)
            i += 2
        }
        return peak.toDouble()
    }

    private fun amplified(buffer: ByteArray, read: Int, gain: Double): ByteArray {
        val out = ByteArray(read); var i = 0
        while (i + 1 < read) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val signed = if (sample > 32767) sample - 65536 else sample
            val v = (signed * gain).toInt().coerceIn(-32768, 32767)
            out[i] = (v and 0xFF).toByte(); out[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    /** Live mic level / heard text for the app panel (no notification). */
    private fun broadcastLevel() {
        updateDiag()
        try {
            sendBroadcast(Intent(ACTION_LEVEL).setPackage(packageName)
                .putExtra(EXTRA_LEVEL, micLevel)
                .putExtra(EXTRA_RMS, micRms.toInt())
                .putExtra(EXTRA_HEARD, lastHeard)
                .putExtra(EXTRA_WAKE_STATE,
                    if (conversationMode) "जागा है — काम सुन रहा है" else "शांत है — Hey Jarvis का इंतज़ार")
                .putExtra(EXTRA_SOURCE, micSourceName)
                .putExtra(EXTRA_ERROR, micError)
                .putExtra(EXTRA_MODEL, modelReady)
                .putExtra(EXTRA_EN_MODEL, enModelReady)
                .putExtra(EXTRA_FRAMES, framesPerSec)
                .putExtra(EXTRA_RECOGNIZER, recognizerState)
                .putExtra(EXTRA_REPLY, CommandProcessor.lastReplyText)
                .putExtra(EXTRA_DIAG, diagLine))
        } catch (e: Exception) {}
    }

    // v5.2: Hindi Vosk hears English "Hey Jarvis" many ways —
    // हे जार्विस / है जारविज / जाविस / जार्बिस… accept them all.
    private val wakeWords = listOf(
        "हे जार्विस", "है जार्विस", "हे जारविस", "है जारविस", "हे जारविज",
        "हेलो जार्विस", "हैलो जार्विस", "हेलो जारविस", "ए जार्विस", "ओ जार्विस",
        "hey jarvis", "hello jarvis", "hi jarvis", "जार्विस", "जारविस",
        "जारविज", "जाविस", "जार्बिस", "जर्विस", "jarvis", "jarwis",
        "हे दोस्त", "हेलो दोस्त", "हैलो दोस्त", "है दोस्त", "ए दोस्त",
        "ओ दोस्त", "hey dost", "hello dost", "दोस्तों", "दोस्त", "dost")

    private fun isJarvisToken(t: String): Boolean {
        val clean = t.trim(',', '।', '.', '!', '?')
        if (clean in setOf("जार्विस", "जारविस", "जारविज", "जाविस", "जार्बिस",
                "जर्विस", "jarvis", "jarwis", "जार्विज", "जारविसा")) return true
        if ((clean.startsWith("जार") || clean.startsWith("जाव") ||
                clean.startsWith("जार्ब") || clean.startsWith("जर्व")) &&
            (clean.contains("विस") || clean.contains("विज") ||
                clean.contains("बिस") || clean.length <= 5)) return true
        return clean.length >= 4 &&
            (editDistance(clean, "जार्विस") <= 2 ||
                editDistance(clean, "जारविस") <= 2 ||
                editDistance(clean, "jarvis") <= 2)
    }

    private fun isDostToken(t: String): Boolean {
        val clean = t.trim(',', '।', '.', '!', '?')
        return clean.contains("दोस्त") || clean == "dost" || clean == "dosto" ||
            (clean.length >= 4 && editDistance(clean, "दोस्त") <= 1) ||
            (clean.length >= 3 && editDistance(clean, "dost") <= 1)
    }

    private fun afterWake(text: String): String? {
        val lower = text.lowercase(Locale.ROOT).trim()
        for (w in wakeWords) {
            val idx = lower.indexOf(w)
            if (idx >= 0) return lower.substring(idx + w.length).trim()
        }
        val tokens = lower.split(" ").filter { it.isNotBlank() }
        for (i in tokens.indices) {
            // Split hearing: "जार विस" / "जार विज" as two tokens.
            if (i + 1 < tokens.size &&
                isJarvisToken(tokens[i] + tokens[i + 1])) {
                return tokens.drop(i + 2).joinToString(" ").trim()
            }
            if (isJarvisToken(tokens[i]) || isDostToken(tokens[i])) {
                return tokens.drop(i + 1).joinToString(" ").trim()
            }
        }
        return null
    }

    private fun editDistance(a: String, b: String): Int {
        if (kotlin.math.abs(a.length - b.length) > 2) return 3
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

    /** v5.2 barge-in / voice stop words. Excludes device commands
     *  like "phone बंद करो" / "flashlight बंद करो". */
    fun isInterrupt(command: String): Boolean {
        val t = command.lowercase(Locale.ROOT).trim()
            .trim(',', '।', '.', '!', '?')
        if (listOf("phone", "फ़ोन", "फोन", "flashlight", "टॉर्च", "लाइट",
                "music", "गाना", "alarm", "youtube", "whatsapp")
                .any { t.contains(it) }) return false
        if (listOf("चुप रहो", "चुप करो", "चुप हो जाओ", "चुप रह", "रुक जाओ",
                "रुक जा", "रुको", "बंद करो", "बन्द करो", "बंद कर दो",
                "शांत हो जाओ", "शांत करो", "stop", "chup raho", "ruk jao",
                "band karo").any { t == it || t.startsWith("$it ") || t.endsWith(" $it") })
            return true
        val tokens = t.split(" ").filter { it.isNotBlank() }
        return tokens.any { it == "चुप" || it == "रुको" } && tokens.size <= 3
    }

    private fun stripWake(command: String): String {
        var cmd = command.trim()
        val re = Regex(
            "^(hey|hello|hi|हेलो|हैलो|हे|है|हेड|ए|ओ)?\\s*(jarvis|jarwis|जार्विस|जारविस|जारविज|जाविस|जार्बिस|जर्विस|दोस्तों|दोस्त|dosto|dost)\\s*[,।]?\\s*",
            RegexOption.IGNORE_CASE)
        while (true) {
            val next = re.replaceFirst(cmd, "").trim()
            if (next == cmd || next.isBlank()) break
            cmd = next
        }
        return cmd
    }

    /** v5.3 strict interrupt: ONLY these words, short utterance,
     *  during TTS. Everything else heard while JARVIS speaks is
     *  discarded, so its own voice can never become a command. */
    fun isStrictInterrupt(command: String): Boolean {
        val t = command.lowercase(Locale.ROOT).trim()
            .trim(',', '।', '.', '!', '?')
        val tokens = t.split(" ").filter { it.isNotBlank() }
        if (tokens.size > 4) return false
        if (listOf("phone", "फ़ोन", "फोन", "flashlight", "टॉर्च", "लाइट",
                "music", "गाना", "alarm", "youtube", "whatsapp")
                .any { t.contains(it) }) return false
        return listOf("चुप रहो", "चुप करो", "चुप हो जाओ", "रुक जाओ",
            "रुक जा", "शांत हो जाओ", "stop", "chup raho", "ruk jao")
            .any { t == it || t.startsWith("$it ") || t.endsWith(" $it") } ||
            (tokens.size <= 2 && tokens.any { it == "चुप" || it == "रुको" })
    }

    /** v5.3 echo filter: recognized text overlapping the currently /
     *  recently spoken reply is JARVIS hearing itself — discard. */
    fun isEchoStrong(heard: String): Boolean {
        if (processor.isEcho(heard)) return true
        val spoken = CommandProcessor.lastReplyText
        if (spoken.isBlank()) return false
        fun toks(x: String) = x.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .split(" ").map { it.trim() }.filter { it.length >= 2 }
        val h = toks(heard); if (h.size < 2) return false
        val sp = toks(spoken).toSet(); if (sp.isEmpty()) return false
        val overlap = h.count { it in sp }
        val recent = System.currentTimeMillis() - processor.lastSpeechEndedAt < 8000
        return (processor.isSpeaking || recent) &&
            overlap >= 2 && overlap.toDouble() / h.size >= 0.4
    }

    /** v5.5 phonetic repair: Vosk small model mishears common Hindi
     *  command words ("चालू करो" -> चालु/छालू/चालो). Map variants to
     *  the real command word before routing, token by token. */
    private fun normalizeHeard(text: String): String {
        val variants = mapOf(
            "चालु" to "चालू", "छालू" to "चालू", "चालो" to "चालू",
            "चालूकरो" to "चालू करो", "चालुकरो" to "चालू करो",
            "चलू" to "चालू", "चालूकर" to "चालू कर",
            "बंदकरो" to "बंद करो", "बन्द" to "बंद",
            "खोलदो" to "खोलो", "खोलकरो" to "खोलो", "खोल" to "खोलो",
            "खोलोकरो" to "खोलो", "लगादो" to "लगाओ", "लगाव" to "लगाओ",
            "बजादो" to "बजाओ", "बजाव" to "बजाओ", "सुनाव" to "सुनाओ",
            "सुनादो" to "सुनाओ", "बताव" to "बताओ", "बतादो" to "बताओ",
            "व्हाट्सएप" to "whatsapp", "वाट्सएप" to "whatsapp",
            "व्हाट्सअप" to "whatsapp", "वॉट्सएप" to "whatsapp",
            "वाट्सप" to "whatsapp", "वाट्सअप" to "whatsapp",
            "यूट्यूब" to "youtube", "यूटूब" to "youtube",
            "यूटयुब" to "youtube", "यू ट्यूब" to "youtube",
            "फ्लैशलाइट" to "flashlight", "फ्लैश" to "flashlight",
            "टार्च" to "टॉर्च", "अलारम" to "alarm", "अलार्म" to "alarm",
            "काल करो" to "कॉल करो", "कोल करो" to "कॉल करो",
            "कौल करो" to "कॉल करो", "फॉन करो" to "फोन करो",
            "काल लगाओ" to "कॉल लगाओ", "कोल लगाओ" to "कॉल लगाओ")
        var out = " " + text.lowercase(Locale.ROOT).trim() + " "
        // Multi-word variants first, then single tokens.
        for ((k, v) in variants.entries.sortedByDescending { it.key.length })
            out = out.replace(" $k ", " $v ")
        // v5.7: "सतीश के पास अनुसार करो" = call करो misheard.
        out = out.replace(Regex("(के पास|को)\\s+(?:अनुसार|अनुसर|अनुसा|अनसार)(\\s+(?:करो|कर|लगाओ))?"),
            "$1 कॉल करो")
        return out.replace(Regex("\\s+"), " ").trim()
    }

    /** Score a transcript: wake/app/command words win, garbage loses. */
    private fun scoreText(t: String): Int {
        if (t.isBlank()) return -1
        val l = normalizeHeard(t)
        var sc = minOf(t.length, 40)
        if (afterWake(t) != null) sc += 60
        val keywords = listOf("whatsapp", "youtube", "flashlight",
            "टॉर्च", "alarm", "call", "कॉल", "खोलो", "open", "बंद",
            "चालू", "लगाओ", "बजाओ", "सुनाओ", "बताओ", "खबर", "news",
            "गाना", "song", "search", "खोजो", "कौन", "क्या", "कैसे",
            "कब", "कहाँ", "कितना", "प्रधानमंत्री", "मुख्यमंत्री",
            "मौसम", "समय", "तारीख", "धन्यवाद", "कैसे हो")
        sc += keywords.count { l.contains(it) } * 25
        val raw = t.lowercase(Locale.ROOT)
        // Only explicit CALL spellings get the intent boost. Ambiguous
        // words like काल/कोल/कौल must not outrank a better transcript.
        if (listOf("call", "कॉल").any { raw.contains(it) }) sc += 30
        if (listOf("अनुसार", "अनुसर", "अनुसा", "अनसार").any { raw.contains(it) }) sc -= 20
        // Devanagari text from Hindi recognizer is usually the real
        // Hindi command; random Latin fragments score lower.
        if (t.any { it in '\u0900'..'\u097F' }) sc += 15
        if (l.contains("[unk]")) sc -= 40
        val tokens = l.split(" ").filter { it.isNotBlank() }
        if (tokens.isNotEmpty() && tokens.distinct().size == 1 &&
            tokens.size > 2) sc -= 30 // repeated garbage word
        return sc
    }

    /** v5.5 low-confidence guard: if nothing recognizable was heard,
     *  ask one short Hindi retry instead of executing a wrong command
     *  or answering gibberish. Questions/study topics always pass. */
    private fun isRecognizable(command: String): Boolean {
        val t = normalizeHeard(command)
        if (t.length < 3) return false
        if (isClearCommand(t) || isInterrupt(t) || isStopListening(t))
            return true
        val known = listOf("कौन", "क्या", "कब", "कहाँ", "कहां", "कैसे",
            "क्यों", "कितना", "कितने", "बताओ", "सुनाओ", "खोलो", "चालू",
            "बंद", "लगाओ", "बजाओ", "चलाओ", "कॉल", "call", "alarm",
            "whatsapp", "youtube", "flashlight", "टॉर्च", "गाना",
            "खबर", "मौसम", "समय", "तारीख", "धन्यवाद", "नमस्ते",
            "हैलो", "hello", "hi", "कैसे हो", "नाम", "मदद", "help",
            "search", "खोजो", "english", "अंग्रेजी", "अंग्रेज़ी",
            "नियम", "सूत्र", "परिभाषा", "समझाओ", "प्रधानमंत्री",
            "मुख्यमंत्री", "राष्ट्रपति", "राजधानी", "into", "गुणा",
            "जोड़", "घटा", "भाग", "back", "बैक", "home", "होम",
            "lock", "लॉक", "camera", "कैमरा", "photo", "फोटो",
            "volume", "आवाज़", "आवाज", "brightness", "रोशनी",
            "battery", "बैटरी", "joke", "चुटकुला", "sms", "message",
            "मैसेज", "note", "नोट", "कहानी", "story", "timer",
            "टाइमर", "reminder", "याद", "सो जाओ", "शुभ", "bye",
            "अलविदा", "facebook", "instagram", "google", "map",
            "रास्ता", "wifi", "bluetooth", "notification", "नोटिफिकेशन")
        if (known.any { t.contains(it) }) return true
        // Fuzzy: any token within edit-distance 1 of a command verb.
        val verbs = listOf("चालू", "बंद", "खोलो", "लगाओ", "बजाओ",
            "सुनाओ", "बताओ", "चलाओ", "कॉल", "खोजो")
        val tokens = t.split(" ").filter { it.length >= 3 }
        return tokens.any { tok -> verbs.any { v ->
            tok == v || editDistance(tok, v) <= 1 } }
    }

    // ================= v5.6 Google online command hearing =================
    // After wake, command hearing is Android's Google SpeechRecognizer
    // online hi-IN (cloud ASR — the accuracy Manish hears from Muse),
    // free with no key. Vosk grammar keeps wake + चुप रहो interrupt;
    // Vosk free text is only wake+command detection and the fallback
    // when Google cannot run (background/screen-off/network). The mic
    // is handed over: Vosk AudioRecord stops before Google starts.

    private fun stopVoskStream() {
        streamGeneration++
        audioThread?.interrupt(); audioThread = null
    }

    private fun muteGoogleBeep(mute: Boolean) {
        if (mute == googleBeepMuted) return
        googleBeepMuted = mute
        try {
            val am = getSystemService(AudioManager::class.java)
            // v5.8: Google beep stream varies by phone (vivo uses
            // notification/system). Mute all three for the WHOLE
            // Google session incl. restarts; unmute only for TTS.
            for (stream in intArrayOf(AudioManager.STREAM_MUSIC,
                    AudioManager.STREAM_NOTIFICATION,
                    AudioManager.STREAM_SYSTEM))
                am?.adjustStreamVolume(stream,
                    if (mute) AudioManager.ADJUST_MUTE
                    else AudioManager.ADJUST_UNMUTE, 0)
        } catch (e: Exception) {}
    }

    /** Start Google hearing if conversation is live and nothing else
     *  owns the mic. Safe to call repeatedly. */
    private fun maybeStartGoogle() {
        if (destroyed || googleActive || !conversationMode || busy ||
            ttsActive || processor.isSpeaking || processor.isAnswering) return
        // v5.7: never restart Google into own TTS tail (echo).
        val tailWait = maxOf(ignoreUntil,
            processor.lastSpeechEndedAt + 900) - System.currentTimeMillis()
        if (tailWait > 0) {
            handler.removeCallbacks(googleRestartCheck)
            handler.postDelayed(googleRestartCheck, tailWait + 100); return
        }
        if (System.currentTimeMillis() < googleFallbackUntil) {
            ensureListening(); return // Vosk fallback window
        }
        if (System.currentTimeMillis() > conversationUntil + 5000) {
            conversationMode = false; ensureListening(); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) return
        val available = try { SpeechRecognizer.isRecognitionAvailable(this) }
            catch (e: Exception) { false }
        if (!available) {
            googleFallback("Phone में Google voice recognition नहीं है", 10 * 60_000L)
            return
        }
        googleActive = true
        stopVoskStream() // hand the mic to Google
        overlay?.state = DostOverlay.State.LISTENING
        setStatus("🟢 अब बोलो, सुन रहा हूँ")
        // Let AudioRecord release before Google opens the mic.
        handler.postDelayed({ if (googleActive && !destroyed) startGoogleSession() }, 200)
    }

    /**
     * Return a bounded list of saved contact display names to bias online
     * speech recognition toward real names. Never reads phone numbers.
     */
    private fun getContactRecognitionHints(): ArrayList<String> {
        // Cache for 5 minutes: Google sessions restart often and querying
        // contacts on every restart would waste battery/CPU.
        val now = System.currentTimeMillis()
        contactHintsCache?.let { if (now - contactHintsAt < 300_000) return ArrayList(it) }
        val hints = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED) return hints

        try {
            contentResolver.query(
                android.provider.ContactsContract.Contacts.CONTENT_URI,
                arrayOf(android.provider.ContactsContract.Contacts.DISPLAY_NAME),
                null, null,
                android.provider.ContactsContract.Contacts.DISPLAY_NAME + " ASC"
            )?.use { cursor ->
                val nameColumn = cursor.getColumnIndex(
                    android.provider.ContactsContract.Contacts.DISPLAY_NAME
                )
                if (nameColumn >= 0) {
                    while (cursor.moveToNext() && hints.size < 300) {
                        val name = cursor.getString(nameColumn)?.trim().orEmpty()
                        if (name.length >= 2 && name.length <= 80 &&
                            !hints.contains(name)) {
                            hints.add(name)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Recognition must continue even if contacts are unavailable.
        }
        contactHintsCache = ArrayList(hints)
        contactHintsAt = now
        return hints
    }

    private fun startGoogleSession() {
        if (destroyed || !googleActive) return
        if (ttsActive || processor.isSpeaking || busy) {
            // Do not reopen AudioRecord while TTS is active or a command is
            // still being processed. resumeRunnable owns the next restart.
            googleActive = false
            return
        }
        try {
            if (googleRecognizer == null) {
                googleRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
                googleRecognizer?.setRecognitionListener(googleListener)
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                // Hindi is the default, but API 34+ Google recognizers can
                // switch between Hindi and English during the same utterance.
                // This improves Hinglish/code-switched speech when the provider
                // supports language switching and both language models exist.
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra("android.speech.extra.ADDITIONAL_LANGUAGES",
                    arrayOf("en-IN", "en-US"))

                if (Build.VERSION.SDK_INT >= 34) {
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_SWITCH", "balanced")
                    putExtra("android.speech.extra.LANGUAGE_SWITCH_ALLOWED_LANGUAGES",
                        arrayOf("hi-IN", "en-IN", "en-US"))
                    putExtra("android.speech.extra.ENABLE_LANGUAGE_DETECTION", true)
                    putExtra("android.speech.extra.LANGUAGE_DETECTION_ALLOWED_LANGUAGES",
                        arrayOf("hi-IN", "en-IN", "en-US"))
                }

                // Give the speech provider the user's saved contact names as
                // recognition hints. This can help with names such as Satish
                // Verma, but is only a hint; final dialing still uses the
                // existing exact-match/confirmation safety logic.
                val contactHints = getContactRecognitionHints()
                if (contactHints.isNotEmpty()) {
                    putStringArrayListExtra(
                        "android.speech.extra.BIASING_STRINGS",
                        contactHints
                    )
                }

                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                // Keep one recognition session open across short utterances
                // when the installed speech provider supports segmented mode.
                intent.putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    1300
                )
                intent.putExtra(
                    RecognizerIntent.EXTRA_SEGMENTED_SESSION,
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS
                )
            }
            googleSegmentSeen = false
            muteGoogleBeep(true)
            googleSessionAt = System.currentTimeMillis()
            googleRecognizer?.startListening(intent)
            recognizerState = "🎧 Google online सुन रहा है (hi-IN)"
        } catch (e: Exception) {
            googleFallback("Google सुनना शुरू नहीं हुआ: ${e.message}", 60_000L)
        }
    }

    private fun stopGoogle(restartVosk: Boolean) {
        googleActive = false
        handler.removeCallbacks(googleRestartCheck)
        try { googleRecognizer?.cancel() } catch (e: Exception) {}
        try { googleRecognizer?.destroy() } catch (e: Exception) {}
        googleRecognizer = null
        googleSegmentSeen = false
        muteGoogleBeep(false)
        if (restartVosk && !destroyed)
            handler.postDelayed({ ensureListening() }, 400)
    }

    /** Google cannot hear right now: Vosk (+Gemini if key) takes over
     *  and the reason is logged for Settings diagnostics. */
    private fun googleFallback(reason: String, forMs: Long) {
        lastGoogleError = reason; lastError = reason
        googleFallbackUntil = System.currentTimeMillis() + forMs
        googleFailStreak = 0
        recognizerState = "⚠️ Google सुनना रुका: $reason — offline सुन रहा हूँ"
        stopGoogle(restartVosk = true)
        updateDiag(); broadcastLevel()
    }

    private fun endConversationToVosk() {
        conversationMode = false
        stopGoogle(restartVosk = true)
        overlay?.state = DostOverlay.State.CALM
        setStatus("🔵 Hey Jarvis बोलो — मैं code word का इंतज़ार कर रहा हूँ")
    }

    /**
     * Google alternatives are already ordered by the recognition service.
     * Prefer an available confidence score; never let our command-keyword
     * heuristic promote a different contact name above the recognizer's best
     * hypothesis (that caused names such as Satish/Papa to be swapped).
     */
    private fun bestGoogleTranscript(results: Bundle?): String {
        val texts = results?.getStringArrayList(
            SpeechRecognizer.RESULTS_RECOGNITION) ?: return ""
        val valid = texts.mapIndexedNotNull { index, value ->
            val candidate = value.trim()
            if (candidate.isBlank()) null else index to candidate
        }
        if (valid.isEmpty()) return ""

        val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
        val scored = valid.filter { (index, _) ->
            confidence?.getOrNull(index)?.let { it >= 0f } == true
        }
        return if (scored.isNotEmpty()) {
            scored.maxByOrNull { (index, _) -> confidence?.getOrNull(index) ?: -1f }
                ?.second.orEmpty()
        } else {
            // Android providers normally return alternatives in best-first order.
            valid.first().second
        }
    }

    private fun handleGoogleResults(results: Bundle?, sessionFinished: Boolean) {
        if (destroyed || !googleActive) return
        val texts = results?.getStringArrayList(
            SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()

        // A late result can arrive as TTS begins. Never interpret the
        // assistant's own speech as a new command.
        if (ttsActive || processor.isSpeaking ||
            System.currentTimeMillis() - processor.lastSpeechEndedAt < 900) {
            val hit = texts.firstOrNull { isStrictInterrupt(it) && !isEchoStrong(it) }
            if (hit != null) interruptSpeech(hit, ByteArray(0), null)
            if (sessionFinished) googleActive = false
            return
        }

        val best = bestGoogleTranscript(results)
        lastAlternatives = texts.filter { it.isNotBlank() }.take(3).joinToString(" | ")
        if (sessionFinished) googleActive = false
        if (best.isBlank()) {
            if (sessionFinished) {
                handler.removeCallbacks(googleRestartCheck)
                handler.postDelayed(googleRestartCheck, 350)
            }
            return
        }

        googleFailStreak = 0
        lastEngine = "Google online (hi-IN)"
        lastHeard = best
        broadcastLevel()
        conversationMode = true
        conversationUntil = System.currentTimeMillis() + 30000
        val recognized = normalizeHeard(best)
        val rest = afterWake(recognized)
        when {
            rest != null && rest.length < 3 -> wakeSignal(greet = true)
            rest != null -> executeCommand(rest, best)
            else -> executeCommand(recognized, best)
        }

        // Segmented sessions remain open after each segment. For providers
        // that do not support them, the normal onResults path restarts once.
        if (sessionFinished) {
            handler.removeCallbacks(googleRestartCheck)
            handler.postDelayed(googleRestartCheck, 1000)
        }
    }

    private val googleListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!ttsActive) overlay?.state = DostOverlay.State.LISTENING
        }

        override fun onBeginningOfSpeech() {
            googleFailStreak = 0
            googleSessionAt = System.currentTimeMillis()
            conversationUntil = System.currentTimeMillis() + 30000
            if (!ttsActive) overlay?.state = DostOverlay.State.LISTENING
        }

        override fun onRmsChanged(rmsdB: Float) {
            micLevel = ((rmsdB + 2f) * 8f).toInt().coerceIn(0, 100)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!googleActive || ttsActive || processor.isSpeaking) return
            val texts = partialResults?.getStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            val best = texts.firstOrNull { it.isNotBlank() && !isEchoStrong(it) } ?: return
            if (best != lastHeard) {
                lastHeard = best
                broadcastLevel()
            }
        }

        @android.annotation.TargetApi(33)
        override fun onSegmentResults(segmentResults: Bundle) {
            if (!googleActive || ttsActive || processor.isSpeaking) return
            googleSegmentSeen = true
            googleSessionAt = System.currentTimeMillis()
            handleGoogleResults(segmentResults, sessionFinished = false)
        }

        @android.annotation.TargetApi(33)
        override fun onEndOfSegmentedSession() {
            if (destroyed || !googleActive) return
            googleActive = false
            if (!ttsActive && !processor.isSpeaking && conversationMode) {
                handler.removeCallbacks(googleRestartCheck)
                handler.postDelayed(googleRestartCheck, 250)
            }
        }

        override fun onResults(results: Bundle?) {
            if (destroyed || !googleActive) return
            // Some providers may deliver a final aggregate after segment
            // callbacks. The segments have already been processed; ignore
            // that aggregate to prevent executing the same command twice.
            if (googleSegmentSeen) {
                googleActive = false
                if (!ttsActive && !processor.isSpeaking && conversationMode) {
                    handler.removeCallbacks(googleRestartCheck)
                    handler.postDelayed(googleRestartCheck, 250)
                }
                return
            }
            handleGoogleResults(results, sessionFinished = true)
        }

        override fun onError(error: Int) {
            if (destroyed || !googleActive) return
            if (ttsActive || processor.isSpeaking) {
                googleActive = false
                return
            }
            val now = System.currentTimeMillis()
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    lastGoogleError = "Google: आवाज़ नहीं आई (error $error)"
                    googleFailStreak++
                    if (!conversationMode || now > conversationUntil ||
                        googleFailStreak >= 8) endConversationToVosk()
                    else handler.postDelayed({
                        if (googleActive) startGoogleSession()
                        else maybeStartGoogle()
                    }, 250)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    lastGoogleError = "Google recognizer busy (error $error)"
                    googleFailStreak++
                    if (googleFailStreak >= 3)
                        googleFallback(lastGoogleError, 30_000L)
                    else handler.postDelayed({
                        if (googleActive) startGoogleSession()
                        else maybeStartGoogle()
                    }, 900)
                }
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER -> googleFallback(
                    "Internet/Google server नहीं मिला (error $error)", 45_000L)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                SpeechRecognizer.ERROR_CLIENT,
                SpeechRecognizer.ERROR_AUDIO -> googleFallback(
                    "Background/screen-off में Google mic नहीं मिला (error $error)",
                    90_000L)
                else -> googleFallback("Google error $error", 60_000L)
            }
            updateDiag()
        }
    }

    /** Barge-in: stop reply NOW, then quiet (interrupt word) or take
     *  the new command in conversation mode. */
    private fun interruptSpeech(heard: String, audio: ByteArray, commandText: String?) {
        processor.stopSpeaking()
        ttsActive = false; busy = false
        ignoreUntil = 0L
        lastHeard = heard; broadcastLevel()
        if (commandText == null || isInterrupt(commandText)) {
            conversationMode = false
            overlay?.state = DostOverlay.State.CALM
            setStatus("🔵 चुप हो गया — Hey Jarvis बोलो, फिर सुनूँगा")
        } else {
            conversationMode = true
            overlay?.state = DostOverlay.State.LISTENING
            setStatus("🎧 रुका — नया काम सुना: $heard")
            val rest = afterWake(commandText)
            handleCommandText(
                if (rest != null && rest.length >= 3) rest
                else commandText.lowercase(Locale.ROOT), heard, audio,
                wakeInAudio = rest != null)
        }
    }

    /** One finished utterance from the continuous stream. */
    private fun onUtterance(rawText: String, audio: ByteArray) {
        val text = normalizeHeard(rawText)
        if (destroyed || ttsActive || processor.isSpeaking || busy) return
        if (isEchoStrong(text)) return // own voice never becomes a command
        val now = System.currentTimeMillis()
        if (now < ignoreUntil) return
        if (now - processor.lastSpeechEndedAt < 3000 && processor.isEcho(text)) return
        val rest = afterWake(text)
        when {
            rest != null && rest.length >= 3 -> {
                conversationMode = true
                handleCommandText(rest, text, audio, wakeInAudio = true)
            }
            rest != null -> {
                // Code word only: spoken greeting, then green listening.
                wakeSignal(greet = true)
            }
            conversationMode || processor.awaitingReply -> {
                handleCommandText(text.lowercase(Locale.ROOT), text, audio,
                    wakeInAudio = false)
            }
            isClearCommand(text) -> {
                conversationMode = true
                handleCommandText(text.lowercase(Locale.ROOT), text, audio,
                    wakeInAudio = false)
            }
            else -> {
                // Before wake: background speech ignored, stay quiet.
                overlay?.state = DostOverlay.State.CALM
            }
        }
    }

    /**
     * Accuracy without mic cycling: if Manish saved his free Gemini
     * key and this is not a low-risk command Vosk hears reliably,
     * transcribe the captured utterance audio with Gemini (same
     * stream, no extra mic session). Any failure -> Vosk text.
     */
    private fun handleCommandText(command: String, heard: String,
                                  audio: ByteArray, wakeInAudio: Boolean) {
        val key = geminiKey()
        // v5.5: Gemini transcription preferred for command accuracy
        // whenever a key is saved; scored against Vosk below so a bad
        // transcription can never replace a clear Vosk command.
        if (key == null || audio.size < 16000 ||
            isStopListening(command) || isInterrupt(command)) {
            if (audio.isNotEmpty()) lastEngine = "Vosk offline (fallback)"
            executeCommand(command, heard)
            return
        }
        busy = true
        setStatus("👂 सुना")
        Thread {
            val transcript = try { geminiTranscribe(key, audio) }
                catch (t: Throwable) { null }
            handler.post {
                busy = false
                if (destroyed) return@post
                val clean = normalizeHeard(transcript?.trim().orEmpty())
                if (clean.length >= 2 &&
                    scoreText(clean) >= scoreText(command) - 10) {
                    lastEngine = "Gemini (audio transcription)"
                    val rest = afterWake(clean)
                    executeCommand(
                        if (rest != null && rest.length >= 3) rest
                        else clean, clean)
                } else executeCommand(command, heard)
            }
        }.start()
    }

    private fun geminiKey(): String? =
        getSharedPreferences("dost_profile", Context.MODE_PRIVATE)
            .getString("gemini_api_key", null)?.trim()?.takeIf { it.length > 10 }

    private fun geminiTranscribe(key: String, pcm: ByteArray): String? {
        val wav = wavBytes(pcm)
        val prompt = "Transcribe this speech exactly as spoken. The speaker " +
            "uses Hindi, English, Hinglish, Nagpuri or Khortha. Write Hindi " +
            "words in Devanagari, English words (app names like WhatsApp, " +
            "YouTube) in English. Reply with ONLY the transcription, nothing else."
        val body = JSONObject().put("contents", JSONArray().put(JSONObject()
            .put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(JSONObject().put("inlineData", JSONObject()
                    .put("mimeType", "audio/wav")
                    .put("data", Base64.encodeToString(wav, Base64.NO_WRAP)))))))
            .put("generationConfig", JSONObject()
                .put("temperature", 0).put("maxOutputTokens", 200))
        for (modelName in listOf("gemini-2.5-flash", "gemini-2.0-flash")) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL("https://generativelanguage.googleapis.com/v1beta/models/" +
                    modelName + ":generateContent").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 6000; conn.readTimeout = 15000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-goog-api-key", key)
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) continue
                val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                val text = JSONObject(resp).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text")?.trim()
                if (!text.isNullOrBlank()) return text.replace("\n", " ").trim()
            } catch (e: Exception) {
            } finally { try { conn?.disconnect() } catch (e: Exception) {} }
        }
        return null
    }

    private fun wavBytes(pcm: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeIntLE(v: Int) { for (i in 0..3) out.write((v shr (8 * i)) and 0xFF) }
        fun writeShortLE(v: Int) { for (i in 0..1) out.write((v shr (8 * i)) and 0xFF) }
        out.write("RIFF".toByteArray(Charsets.US_ASCII)); writeIntLE(36 + pcm.size)
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII)); writeIntLE(16)
        writeShortLE(1); writeShortLE(1); writeIntLE(16000); writeIntLE(32000)
        writeShortLE(2); writeShortLE(16)
        out.write("data".toByteArray(Charsets.US_ASCII)); writeIntLE(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    private fun executeCommand(rawCommand: String, heardFull: String) {
        val command = normalizeHeard(stripWake(rawCommand))
        if (isInterrupt(command)) {
            // Voice stop: silence + quiet pause; wake word resumes.
            processor.stopSpeaking(); busy = false; conversationMode = false
            overlay?.state = DostOverlay.State.CALM
            setStatus("🔵 चुप हो गया — Hey Jarvis बोलो, फिर सुनूँगा")
            return
        }
        if (command.isBlank()) {
            wakeSignal(greet = true)
            return
        }
        if (isStopListening(command)) {
            conversationMode = false
            processor.speak("ठीक है दोस्त, शांत हो रहा हूँ। Hey Jarvis बोलोगे तो जाग जाऊँगा")
            return
        }
        if (!isRecognizable(command)) {
            // Low confidence: show what was heard, one short retry,
            // never execute a guessed/wrong command.
            conversationMode = true
            conversationUntil = System.currentTimeMillis() + 20000
            overlay?.state = DostOverlay.State.LISTENING
            lastHeard = heardFull; broadcastLevel()
            setStatus("🟢 सुना: “$heardFull” — समझ नहीं आया, फिर से बोलो")
            processor.speak("समझ नहीं आया दोस्त, फिर से बोलो")
            busy = false
            return
        }
        conversationMode = true
        val now = System.currentTimeMillis()
        if (command == lastCommandText && now - lastCommandAt < 4000) return
        lastCommandText = command; lastCommandAt = now
        setStatus("👂 सुना: “$heardFull”\n▶ काम: $command")
        Toast.makeText(this, "सुना: $heardFull", Toast.LENGTH_SHORT).show()
        saveHistory(command)
        busy = true
        val handled = try { processor.handle(command) }
            catch (t: Throwable) { processor.speak("ये काम नहीं हो पाया दोस्त"); true }
        if (!handled) {
            // Short retry line only; green state remains for retry
            // WITHOUT saying the wake word again.
            conversationMode = true
            conversationUntil = System.currentTimeMillis() + 20000
            overlay?.state = DostOverlay.State.LISTENING
            processor.speak("समझ नहीं आया दोस्त, फिर से बोलो")
            setStatus("🟢 समझ नहीं आया — फिर से बोलो, सुन रहा हूँ (सुना था: “$heardFull”)")
        } else if (!processor.isSpeaking && !processor.isAnswering) {
            processor.speak("समझ नहीं आया दोस्त, फिर से बोलो")
        }
        // busy clears in resumeRunnable after TTS + cooldown.
        if (!processor.isSpeaking && !processor.isAnswering) busy = false
    }

    private fun saveHistory(command: String) {
        try {
            val prefs = getSharedPreferences("jarvis_history", Context.MODE_PRIVATE)
            val old = prefs.getString("tasks", "") ?: ""
            val lines = (listOf(command) + old.split("\n").filter { it.isNotBlank() })
                .take(50)
            prefs.edit().putString("tasks", lines.joinToString("\n")).apply()
        } catch (e: Exception) {}
    }

    /** v5.3 forgiving: clear direct commands/questions act even
     *  WITHOUT the wake word — wake is optional, not a gate Manish
     *  can fail. Background chatter without clear intent stays quiet. */
    private fun isClearCommand(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        fun has(vararg w: String) = w.any { t.contains(it) }
        val device = has("flashlight", "टॉर्च", "टार्च", "फ्लैशलाइट", "लाइट", "बत्ती") &&
            has("on", "off", "ऑन", "ऑफ", "चालू", "बंद", "बन्द", "जला", "बुझा")
        val openApp = has("खोलो", "open", "खोल", "चलाओ", "play") &&
            has("whatsapp", "व्हाट्सएप", "youtube", "यूट्यूब", "facebook", "फेसबुक",
                "instagram", "इंस्टाग्राम", "camera", "कैमरा", "gallery", "गैलरी",
                "गाना", "song", "music", "browser", "chrome")
        val nav = has("back करो", "बैक करो", "home जाओ", "होम जाओ", "पीछे जाओ")
        val news = has("खबर", "news", "न्यूज़", "मौसम", "weather") &&
            has("सुनाओ", "बताओ", "क्या", "कैसा")
        val maths = has("into", "गुणा", "जोड़", "घटा", "भाग", "plus", "minus",
            "multiply", "divide", "वर्गमूल", "पहाड़ा") ||
            (has("कितना होता", "कितने होते") &&
                t.any { it.isDigit() } || has("दो into", "तीन into"))
        val question = has("प्रधानमंत्री", "मुख्यमंत्री", "राष्ट्रपति", "राजधानी",
            "prime minister", "chief minister") ||
            (has("कौन है", "कौन हैं", "क्या है", "कब है", "कहाँ है", "कैसे है") &&
                has("भारत", "झारखंड", "गिरिडीह", "दिल्ली", "रांची", "india"))
        val alarm = has("alarm", "अलार्म", "timer", "टाइमर", "reminder") &&
            has("लगाओ", "set", "हटा", "बंद", "चालू", "मिनट", "बजे")
        val call = has("कॉल करो", "call करो", "फोन लगाओ", "कॉल लगाओ", "phone लगाओ",
            "काल करो", "कोल करो", "कौल करो", "फोन करो", "के पास कॉल", "को कॉल",
            "के पास अनुसार", "को अनुसार", "अनुसार करो")
        val search = has("search करो", "खोजो", "google पर", "गूगल पर")
        val help = has("क्या क्या कर सकते", "क्या-क्या कर सकते", "क्या कर सकते हो")
        val timeDate = has("कितने बजे", "समय क्या", "तारीख क्या", "आज कौन सा दिन")
        return device || openApp || nav || news || maths || question ||
            alarm || call || search || help || timeDate
    }

    private fun isLowRiskExact(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        val torch = listOf("flashlight", "टॉर्च", "टार्च", "फ्लैशलाइट", "बत्ती", "लाइट")
            .any { t.contains(it) }
        val nav = listOf("back", "बैक", "home", "होम", "पीछे").any { t.contains(it) }
        return torch || nav
    }

    private fun setStatus(text: String, notify: Boolean = true) {
        if (text == lastStatus) return // v5.8 no flicker on restart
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
        val channelId = "jarvis_listening"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, "JARVIS", NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 2,
            Intent(this, AssistantService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE)
        val wake = PendingIntent.getService(this, 3,
            Intent(this, AssistantService::class.java).setAction(ACTION_WAKE),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 4,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channelId)
            .setContentTitle("JARVIS").setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "शांत करो", pause)
            .addAction(android.R.drawable.ic_btn_speak_now, "जागो", wake)
            .addAction(android.R.drawable.ic_lock_power_off, "⏹ बंद करो", stop)
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    companion object {
        const val ACTION_STOP = "com.manish.dost.STOP"
        const val ACTION_PAUSE = "com.manish.dost.PAUSE"
        const val ACTION_WAKE = "com.manish.dost.WAKE"
                const val ACTION_STATUS = "com.manish.dost.STATUS"
        const val ACTION_MIC_TEST = "com.manish.dost.MIC_TEST"
        const val ACTION_START = "com.manish.dost.START"
        const val ACTION_SPEAK_TEST = "com.manish.dost.SPEAK_TEST"
        const val ACTION_LEVEL = "com.manish.dost.LEVEL"
        const val ACTION_COMMAND = "com.manish.dost.COMMAND"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_EN_MODEL = "en_model"
        const val EXTRA_FRAMES = "frames"
        const val EXTRA_RECOGNIZER = "recognizer"
        const val EXTRA_STATUS = "status"
        const val EXTRA_LEVEL = "level"
        const val EXTRA_RMS = "rms"
        const val EXTRA_HEARD = "heard"
        const val EXTRA_WAKE_STATE = "wake_state"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_ERROR = "error"
        const val EXTRA_MODEL = "model"
        const val EXTRA_REPLY = "reply"
        const val EXTRA_DIAG = "diag"
        // v5.2 live hearing state for the app panel.
        @Volatile var micLevel: Int = 0
        @Volatile var micRms: Double = 0.0
        @Volatile var lastHeard: String = ""
        @Volatile var micSourceName: String = "MIC"
        @Volatile var micError: String = ""
        @Volatile var modelReady: Boolean = false
        @Volatile var enModelReady: Boolean = false
        @Volatile var framesPerSec: Int = 0
        @Volatile var recognizerState: String = "तैयार हो रहा है"
        @Volatile var calibratedFloor: Int = 0
        @Volatile var lastError: String = ""
        @Volatile var wakeCount: Int = 0
        @Volatile var diagLine: String = "तैयार हो रहा है"
        // v5.6 hearing diagnostics for Settings.
        @Volatile var lastEngine: String = "अभी कोई command नहीं"
        @Volatile var lastAlternatives: String = ""
        @Volatile var lastGoogleError: String = ""
        const val EXTRA_CONTINUOUS = "continuous"
        @Volatile var isRunning: Boolean = false
        @Volatile var lastStatus: String =
            "😌 JARVIS शांत है — “Hey Jarvis” बोलो, तभी सुनूँगा"
        private const val NOTIFICATION_ID = 1001

        // ---- v5.1 always-on listening ----
        private fun alwaysOnPrefs(context: Context) =
            context.getSharedPreferences("jarvis_always_on", Context.MODE_PRIVATE)

        /** Default ON; v5.1 update forces ON once even if the circle
         *  had been toggled off before. */
        fun migrateAlwaysOn(context: Context) {
            try {
                val p = alwaysOnPrefs(context)
                if (!p.getBoolean("migrated_v51", false)) {
                    p.edit().putBoolean("listening_enabled", true)
                        .putBoolean("migrated_v51", true)
                    .putBoolean("migrated_v53", true)
                    .putBoolean("migrated_v54", true).apply()
                }
                // v5.3: force ON once — a v5.2 stop tap must not leave
                // JARVIS deaf after the update.
                if (!p.getBoolean("migrated_v53", false)) {
                    p.edit().putBoolean("listening_enabled", true)
                        .putBoolean("migrated_v53", true).apply()
                }
                // v5.4: force ON once more — wake must start by itself.
                if (!p.getBoolean("migrated_v54", false)) {
                    p.edit().putBoolean("listening_enabled", true)
                        .putBoolean("migrated_v54", true).apply()
                }
            } catch (e: Exception) {}
        }

        fun setListeningEnabled(context: Context, enabled: Boolean) {
            try {
                alwaysOnPrefs(context).edit()
                    .putBoolean("listening_enabled", enabled)
                    .putBoolean("migrated_v51", true)
                    .putBoolean("migrated_v53", true).apply()
            } catch (e: Exception) {}
        }

        fun isListeningEnabled(context: Context): Boolean {
            migrateAlwaysOn(context)
            return alwaysOnPrefs(context).getBoolean("listening_enabled", true)
        }

        /** Start listening by itself; alarm fallback if the system
         *  blocks a background foreground-service start. */
        fun ensureAlwaysOn(context: Context): Boolean {
            migrateAlwaysOn(context)
            if (!isListeningEnabled(context)) return false
            scheduleKeeper(context)
            return try {
                val svc = Intent(context, AssistantService::class.java)
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc)
                else context.startService(svc)
                true
            } catch (e: Exception) {
                scheduleRestart(context, 5000)
                false
            }
        }

        fun scheduleRestart(context: Context, delayMs: Long) =
            scheduleAlarm(context, 7101, delayMs)

        /** Periodic keeper: every 15 min check listening is alive. */
        fun scheduleKeeper(context: Context) =
            scheduleAlarm(context, 7102, 15 * 60 * 1000L)

        private fun scheduleAlarm(context: Context, requestCode: Int, delayMs: Long) {
            try {
                val pi = PendingIntent.getBroadcast(context, requestCode,
                    Intent(context, RestartReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val am = context.getSystemService(AlarmManager::class.java)
                val at = System.currentTimeMillis() + delayMs
                val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
                try {
                    if (exact) am.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, at, pi)
                    else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                } catch (e: Exception) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
                }
            } catch (e: Exception) {}
        }
        private const val COOLDOWN_MS = 1100L
        private const val ECHO_GRACE_MS = 700L
    }
}
