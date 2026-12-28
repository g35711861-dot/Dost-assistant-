package com.manish.dost

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.app.SearchManager
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.BatteryManager
import android.provider.AlarmClock
import android.app.AlarmManager
import android.app.PendingIntent
import java.util.Calendar
import android.provider.Settings
import android.telephony.SmsManager
import java.util.Locale
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import org.json.JSONArray

/** Fixed Hindi/English voice commands. No AI API key is needed. */
class CommandProcessor(private val context: Context) {

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<String>()

    // --- Self-echo protection (v3.2) ---
    // Service pauses the recognizer in onSpeechStart, which speak() fires
    // synchronously BEFORE any audio comes out, and resumes only after
    // onSpeechFinished (real UtteranceProgressListener done/error for ALL
    // queued utterances) plus a cooldown in the service. No fixed timers.
    var onSpeechStart: (() -> Unit)? = null
    var onSpeechFinished: (() -> Unit)? = null
    @Volatile var isSpeaking = false
        private set
    @Volatile var lastSpeechEndedAt = 0L
        private set
    /** True when दोस्त asked a question and Manish's next sentence is the answer. */
    @Volatile var awaitingReply = false
    /** "alarm"/"timer"/"reminder" when दोस्त asked कितने बजे/कितने मिनट. */
    @Volatile private var pendingTimeKind: String? = null
    /** True while an online Q&A lookup is running (one task at a time). */
    @Volatile var isAnswering = false
        private set
    @Volatile var answeringSince = 0L
        private set
    fun forceResetAnswering() { isAnswering = false; answeringSince = 0L }
    private var utteranceCounter = 0
    private val activeUtterances = mutableSetOf<String>()
    private val recentlySpoken = mutableListOf<Pair<Long, String>>()
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var torchOn = false
    private var torchCallbackRegistered = false
    // v4.4 free AI brain (Gemini, user's own free key, phone-only storage)
    private val aiHistory = mutableListOf<Pair<String,String>>()

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                // v5.5: primary language Hindi ONLY. Never fall back to
                // an English TTS language/voice based on input language.
                val hindi = Locale("hi", "IN")
                val result = tts?.setLanguage(hindi)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    lastReplyText = "⚠️ Hindi आवाज़ phone में नहीं है — Settings में Google TTS Hindi voice download करो"
                }
                // Cheerful friendly dost voice (v3.3): Manish said the old
                // voice sounded sad/crying. Pick the best Hindi voice the
                // phone offers (high-quality/network, male if available),
                // slightly higher pitch + brisk rate = happy, not slow/low.
                try {
                    val voices = tts?.voices?.filter {
                        it.locale?.language == "hi" &&
                        !it.features.contains(android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                    } ?: emptyList()
                    // Manish wants a sweet female, cheerful voice
                    // ("मेरी गर्लफ्रेंड के जैसा", sweet female voice).
                    // Google Hindi voice ids: hia/hic/hie = female,
                    // hib/hid/hif = male.
                    fun femaleScore(name: String): Int {
                        val n = name.lowercase(Locale.ROOT)
                        return when {
                            n.contains("female") -> 3
                            Regex("hi[-_]in[-_]x[-_]hi[ace]([-_]|[$])").containsMatchIn(n) -> 2
                            n.contains("male") || Regex("hi[-_]in[-_]x[-_]hi[bdf]([-_]|[$])").containsMatchIn(n) -> -1
                            else -> 0
                        }
                    }
                    val savedVoice = try {
                        context.getSharedPreferences("dost_profile", Context.MODE_PRIVATE)
                            .getString("tts_voice_name", null)
                    } catch (e: Exception) { null }
                    val best = voices.firstOrNull { it.name == savedVoice }
                        ?: voices.maxWithOrNull(compareBy(
                        { femaleScore(it.name) },
                        { it.quality },
                        { if (it.isNetworkConnectionRequired) 1 else 0 }))
                    if (best != null) tts?.voice = best
                } catch (e: Exception) {}
                tts?.setPitch(1.12f)
                tts?.setSpeechRate(1.05f)
                try { tts?.setAudioAttributes(speechAttributes) } catch (e: Exception) {}
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) = utteranceFinished(utteranceId)
                    @Deprecated("deprecated") override fun onError(utteranceId: String?) =
                        utteranceFinished(utteranceId)
                    override fun onError(utteranceId: String?, errorCode: Int) =
                        utteranceFinished(utteranceId)
                })
                ttsReady = true
                val queued = pendingSpeech.toList(); pendingSpeech.clear()
                queued.forEach { enqueueSpeech(it) }
                if (queued.isEmpty() && activeUtterances.isEmpty() && isSpeaking) {
                    // speak() was called before init but nothing queued (edge).
                    isSpeaking = false; lastSpeechEndedAt = System.currentTimeMillis()
                    onSpeechFinished?.invoke()
                }
            } else {
                // TTS failed: never leave the recognizer paused forever,
                // and never queue speech that will never play.
                pendingSpeech.clear()
                lastReplyText = "⚠️ आवाज़ (TTS) चालू नहीं हुई — phone Settings में Google TTS Hindi voice check करो"
                isSpeaking = false; lastSpeechEndedAt = System.currentTimeMillis()
                onSpeechFinished?.invoke()
            }
        }
    }

    private fun requestAudioFocus() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAttributes)
                .setWillPauseWhenDucked(false)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } catch (e: Exception) {}
    }

    private fun abandonAudioFocus() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
        } catch (e: Exception) {}
        audioFocusRequest = null
    }

    private fun utteranceFinished(utteranceId: String?) {
        synchronized(activeUtterances) {
            if (utteranceId != null) activeUtterances.remove(utteranceId)
            if (activeUtterances.isNotEmpty()) return
        }
        isSpeaking = false
        lastSpeechEndedAt = System.currentTimeMillis()
        abandonAudioFocus()
        onSpeechFinished?.invoke()
    }

    private fun enqueueSpeech(text: String) {
        val id = "dost-${++utteranceCounter}"
        synchronized(activeUtterances) { activeUtterances.add(id) }
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.85f) // v5.3: slightly lower = less self-echo
        }
        val result = tts?.speak(text, TextToSpeech.QUEUE_ADD, params, id)
        if (result == TextToSpeech.ERROR) utteranceFinished(id)
    }

    // Local profile (v3.3): name saved on this phone only, no server/login.
    // Whoever uses the app sets their name; दोस्त addresses them by it.
    private val profilePrefs by lazy {
        context.getSharedPreferences("dost_profile", Context.MODE_PRIVATE) }
    fun savedName(): String? =
        profilePrefs.getString("user_name", null)?.takeIf { it.isNotBlank() }
    fun saveName(name: String) {
        profilePrefs.edit().putString("user_name", name.trim()).apply()
    }

    /** Voice picker (v5.0): Hindi voices on this phone, best first. */
    fun hindiVoiceNames(): List<String> = try {
        (tts?.voices?.filter {
            it.locale?.language == "hi" &&
            !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        } ?: emptyList())
            .sortedWith(compareByDescending<android.speech.tts.Voice> {
                if (it.locale?.language == "hi") 1 else 0
            }.thenByDescending { it.quality })
            .map { it.name }
    } catch (e: Exception) { emptyList() }

    fun currentVoiceName(): String? = try { tts?.voice?.name } catch (e: Exception) { null }

    fun applyVoice(name: String): Boolean = try {
        val v = tts?.voices?.firstOrNull { it.name == name }
        if (v == null) false else {
            tts?.voice = v
            tts?.setPitch(1.12f); tts?.setSpeechRate(1.05f)
            profilePrefs.edit().putString("tts_voice_name", name).apply()
            speak("हैलो दोस्त, मैं JARVIS हूँ। ये आवाज़ कैसी लगी? अच्छी लगे तो यही रख लो")
            true
        }
    } catch (e: Exception) { false }

    /** v5.2 STOP: immediately silence TTS and clear the whole queue. */
    fun stopSpeaking() {
        pendingSpeech.clear()
        synchronized(activeUtterances) { activeUtterances.clear() }
        try { tts?.stop() } catch (e: Exception) {}
        if (isSpeaking) {
            isSpeaking = false
            lastSpeechEndedAt = System.currentTimeMillis()
            abandonAudioFocus()
            try { onSpeechFinished?.invoke() } catch (e: Exception) {}
        }
    }

    fun speak(rawText: String) {
        // Address: saved profile name, else दोस्त. NEVER @NAME@ (Manish
        // removed it, 27 Dec 2026: "@NAME@ बोलना नहीं है, दोस्त सिर्फ").
        var text = rawText.replace("@NAME@", savedName() ?: "दोस्त").trim()
        if (text.isBlank()) return
        // v5.2: cap reply length — no endless talking/looping speech.
        if (text.length > 700) text = text.take(700).trim() +
            "… बस इतना ही दोस्त, और जानना हो तो फिर पूछो"
        val now = System.currentTimeMillis()
        synchronized(recentlySpoken) {
            // Dedupe: same line again within 10 s is never re-spoken.
            if (recentlySpoken.any { it.second == text && now - it.first < 10000 }) return
            recentlySpoken.add(now to text)
            recentlySpoken.removeAll { now - it.first > 20000 }
        }
        lastReplyText = text
        if (!isSpeaking) {
            isSpeaking = true
            requestAudioFocus()
            // Hard-pause the recognizer BEFORE audio starts (synchronous).
            try { onSpeechStart?.invoke() } catch (e: Exception) {}
        }
        if (!ttsReady) {
            if (pendingSpeech.size < 3) pendingSpeech.add(text)
            return
        }
        // Never let a long queue build up behind a reply.
        synchronized(activeUtterances) {
            if (activeUtterances.size >= 4) return
        }
        enqueueSpeech(text)
    }

    /** v5.5: English ONLY for an explicitly requested English turn.
     *  Still spoken by the Hindi voice; next reply is Hindi again. */
    fun speakEnglish(text: String) = speak(text)

    private fun hasDevanagari(t: String) = t.any { it in '\u0900'..'\u097F' }

    /** Translate a non-Hindi web answer to Hindi before speaking it.
     *  English snippets must never be spoken as the reply. */
    private fun ensureHindi(answer: String?): String? {
        if (answer.isNullOrBlank()) return null
        if (hasDevanagari(answer)) return answer
        return translateOnline(answer.take(450), "en", "hi")
            ?.takeIf { hasDevanagari(it) }
    }

    /**
     * True if [heard] looks like दोस्त's own recent speech picked up by the mic.
     * Only applied by the service during speech / right after it ends, so a
     * genuine answer repeating a name (e.g. "सतीश वर्मा") a moment later,
     * after the cooldown, is still accepted.
     */
    fun isEcho(heard: String): Boolean {
        val heardTokens = echoTokens(heard)
        // <3 tokens is likely Manish's short answer (e.g. "सतीश वर्मा"),
        // not an echo fragment; speech/cooldown discarding covers the rest.
        if (heardTokens.size < 3) return false
        val now = System.currentTimeMillis()
        val recent = synchronized(recentlySpoken) {
            recentlySpoken.filter { now - it.first < 20000 }.map { it.second }
        }
        for (spoken in recent) {
            val spokenTokens = echoTokens(spoken).toSet()
            if (spokenTokens.isEmpty()) continue
            val overlap = heardTokens.count { it in spokenTokens }
            if (overlap >= 2 && overlap.toDouble() / heardTokens.size >= 0.5) return true
        }
        return false
    }

    private fun echoTokens(text: String): List<String> =
        text.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .split(" ").map { it.trim() }.filter { it.length >= 2 }

    fun shutdown() {
        abandonAudioFocus()
        tts?.stop(); tts?.shutdown()
    }

    /** Returns true if the text was understood as a command. */
    fun handle(raw: String): Boolean {
        awaitingReply = false // this sentence consumes any pending question
        val text = raw.lowercase(Locale.ROOT).trim()
        var cmd = text
        // Code word only: strip हे/hey + दोस्त variants from the start,
        // repeatedly, so दोस्त never enters the command/contact name.
        val wakeRe = Regex(
            "^(hey|hello|हेलो|हैलो|हे|हेड|ए|ओ)?\\s*(jarvis|जार्विस|जारविस|दोस्तों|दोस्त|dosto|dost)\\s*[,।]?\\s*")
        while (true) {
            val next = wakeRe.replaceFirst(cmd, "").trim()
            if (next == cmd || next.isBlank()) break
            cmd = next
        }
        for (w in listOf("hey dost", "hello dost", "हे दोस्त", "हेलो दोस्त"))
            cmd = cmd.replace(w, " ")
        cmd = cmd.replace(Regex("\\s+"), " ").trim()
        // Normalize regional speech variants and conversational command forms
        // before intent detection. Keep contact words/names intact.
        cmd = normalizeCommandWords(repairCallMishear(normalizeLocal(cmd)))

        // v5.8: answer to "चालू करूँ या बंद?"
        if (pendingTorchAsk) {
            val v = parseOnOff(cmd, torchOn)
            val toks = cmd.split(" ")
            val explicit = toks.any { it in setOf("चालू","चालु","ऑन","on","जलाओ","बंद","बन्द","ऑफ","off","बुझाओ") }
            if (explicit && v != null) {
                pendingTorchAsk = false; setTorch(v); return true
            }
            pendingTorchAsk = false
        }

        // v5.6: answer to a pending contact choice/confirmation
        // ("पहला" / "हाँ" / पूरा नाम / "नहीं") comes first.
        if (pendingChoices != null && handleContactChoice(cmd)) return true

        // v5.6 CALL PRIORITY (Manish 28 Dec: "Sikandar Adav के पास
        // कॉल करो" पर app खबर सुनाने लगा). A clear call phrase routes
        // to call FIRST — before help/brain/search/question/news —
        // and NEVER falls through: contact not found = spoken Hindi
        // reason, not news/Q&A. Only a real question form
        // ("प्रधानमंत्री कौन है") is excluded.
        if (hasStrongCallPhrase(cmd) && !isQuestionForm(cmd)) {
            val name = extractCallName(cmd)
            when {
                name.isNotBlank() && name.split(" ").any { it.length >= 2 } ->
                    callContact(name, cmd)
                else -> {
                    val spotted = spotContactName(cmd)
                    if (spotted != null) callContact(spotted, cmd)
                    else { awaitingReply = true
                        speak("किसे call करूँ दोस्त, नाम बोलो") }
                }
            }
            return true
        }

        // v5.5 language rule: reply Hindi ALWAYS (even if he speaks
        // English/Hinglish). English only for this one turn when he
        // explicitly asks "इसका English करके बताओ" / "English में बताओ".
        val wantsEnglish = containsAny(cmd, "english करके", "english में बताओ",
            "english में बोलो", "english में जवाब", "अंग्रेजी में बताओ",
            "अंग्रेज़ी में बताओ", "अंग्रेजी करके", "अंग्रेज़ी करके",
            "answer in english", "reply in english", "in english please")
        if (wantsEnglish && !containsAny(cmd, "क्या कहते हैं")) {
            var rest = cmd
            for (p in listOf("इसका english करके बताओ", "इसको english करके बताओ",
                    "english करके बताओ", "english में बताओ", "english में बोलो",
                    "english में जवाब दो", "english में जवाब", "अंग्रेजी में बताओ",
                    "अंग्रेज़ी में बताओ", "अंग्रेजी करके बताओ", "अंग्रेज़ी करके बताओ",
                    "answer in english", "reply in english", "in english please",
                    "english करके", "अंग्रेजी करके", "अंग्रेज़ी करके"))
                rest = rest.replace(p, " ")
            rest = rest.replace(Regex("\\s+"), " ").trim()
                .trim(' ', ',', '।', '?')
            if (rest.isBlank() || rest in setOf("इसका", "इसको", "इसे", "ये", "यह",
                    "उसका", "उसे", "इस", "जवाब", "बताओ")) {
                // Translate the previous reply, this turn only.
                val prev = lastReplyText
                if (prev.isBlank()) speak("पहले कुछ पूछो दोस्त, फिर English करके बताऊँगी")
                else if (!hasDevanagari(prev)) speakEnglish(prev)
                else {
                    isAnswering = true; answeringSince = System.currentTimeMillis()
                    Thread {
                        val tr = try { translateOnline(prev.take(450), "hi", "en") }
                            catch (t: Throwable) { null }
                        isAnswering = false; answeringSince = 0L
                        if (tr != null) speakEnglish(tr)
                        else speak("दोस्त, English अनुवाद अभी नहीं हो पाया")
                    }.start()
                }
            } else answerQuestion(rest, english = true)
            return true
        }

        if (pendingSms != null && containsAny(cmd, "हाँ भेज", "हां भेज", "yes")) {
            sendSms(cmd); return true
        }
        // v4.0: command MEANINGS first. Help/alarm/search/play are commands
        // even when they contain क्या/कितने ("आप क्या क्या कर सकते हैं" must
        // list abilities, never "समझ नहीं आया").
        pendingTimeKind?.let { kind ->
            pendingTimeKind = null
            val rebuilt = when (kind) {
                "timer" -> if (parseDurationSeconds(cmd) != null) "$cmd timer"
                           else "$cmd मिनट timer"
                "reminder" -> "$cmd बाद reminder"
                else -> if (containsAny(cmd, "बजे", "सुबह", "शाम", "रात"))
                            "$cmd alarm" else "$cmd बजे alarm"
            }
            handleAlarmTimer(rebuilt); return true
        }
        if (isHelpIntent(cmd)) { help(); return true }
        // v4.3 brain: calculator / unit / date / notes / dictionary /
        // alarm-delete BEFORE question routing ("दो into दो कितना होता
        // है" is maths, not a web question; "alarm हटा दो" is delete).
        if (handleBrain(cmd)) return true
        if (isAlarmTimerIntent(cmd)) { handleAlarmTimer(cmd); return true }
        if (handleSearchPlay(cmd)) return true
        // v3.9 HARD RULE (Manish phone test): a question is NEVER a call.
        // "भारत का प्रधानमंत्री कौन है" was turning into "Bahadur Yadav को
        // call करूँ?" because कौन misheard as कॉल/काल triggered fuzzy call
        // intent and loose contact matching invented a person. Questions
        // route to Q&A/news BEFORE any contact matching, always.
        if (isComplexTask(cmd)) { planTask(cmd); return true }
        if (isQuestion(cmd)) {
            when {
                containsAny(cmd, "खबर", "समाचार", "news", "न्यूज़", "न्यूज") ->
                    speakNews(cmd)
                containsAny(cmd, "मौसम", "weather", "बारिश", "तापमान") ->
                    speakWeather(cmd)
                containsAny(cmd, "कितने बजे", "समय", "time") -> {
                    val now = java.text.SimpleDateFormat("h:mm a",
                        Locale("hi", "IN")).format(java.util.Date())
                    speak("अभी $now बजे हैं")
                }
                containsAny(cmd, "तारीख", "कौन सा दिन", "date") -> {
                    val d = java.text.SimpleDateFormat("EEEE, d MMMM yyyy",
                        Locale("hi", "IN")).format(java.util.Date())
                    speak("आज $d है")
                }
                containsAny(cmd, "तुम कौन", "तुम्हारा नाम", "your name") ->
                    speak("मैं आपकी दोस्त हूँ @NAME@, आपकी अपनी personal assistant")
                containsAny(cmd, "मेरा नाम") ->
                    speak(savedName()?.let { "आपका नाम $it है" }
                        ?: "नाम अभी save नहीं है दोस्त")
                containsAny(cmd, "कैसे हो", "क्या हाल", "kaise ho", "how are you") ->
                    speak("मैं एकदम बढ़िया हूँ @NAME@! आप बताओ, क्या हाल है")
                else -> answerQuestion(cmd)
            }
            return true
        }
        // Fuzzy intent (v3.3): 1-2 words misheard should still work, like
        // Google Assistant. Keyword spotting + ignore garbage/filler words.
        // Study/topic phrases without question words ("न्यूटन का नियम",
        // "रोशनी की गति") are questions, never device commands.
        if (isStudyTopic(cmd)) { answerQuestion(cmd); return true }
        fuzzyIntent(cmd)?.let { return it }
        return when {
            containsAny(cmd, "back करो", "back kar", "बैक करो", "बैक कर", "पीछे जाओ",
                "पीछे करो", "वापस जाओ", "go back") -> { navigate("back"); true }
            containsAny(cmd, "home जाओ", "home screen", "होम जाओ", "होम स्क्रीन",
                "go home", "घर जाओ") -> { navigate("home"); true }
            containsAny(cmd, "recent", "रीसेंट", "हाल के app", "हाल के ऐप") -> {
                navigate("recents"); true
            }
            containsAny(cmd, "flashlight", "torch", "टॉर्च", "टार्च", "फ्लैशलाइट", "फ्लैश", "flash", "बत्ती", "लाइट", "light") -> {
                torchCommand(cmd); true
            }
            containsAny(cmd, "lock", "लॉक", "बंद करो phone", "phone बंद", "फ़ोन बंद", "फोन बंद", "phone band karo", "mobile lock") -> {
                lockPhone(); true
            }
            containsAny(cmd, "music", "गाना", "म्यूजिक", "संगीत", "song", "gana", "gaana", "प्ले करो") &&
                !containsAny(cmd, "youtube", "यूट्यूब") -> {
                playMusic(cmd); true
            }
            hasExplicitCall(cmd) -> {
                callContact(extractCallName(cmd), raw.trim()); true
            }
            containsAny(cmd, "खोलो", "open", "kholo", "चालू करो", "khol", "start karo", "launch") -> {
                val name = extractObject(cmd)
                openApp(name); true
            }
                        containsAny(cmd, "कैसे हो", "क्या हाल", "kaise ho", "kya haal", "how are you") -> {
                speak("मैं एकदम बढ़िया हूँ @NAME@! आप बताओ, क्या हाल है, कोई काम है तो बोलो ना"); true
            }
            containsAny(cmd, "धन्यवाद", "thank", "शुक्रिया", "shukriya") -> {
                speak("अरे @NAME@, इसमें धन्यवाद कैसा! आपका काम करना ही तो मेरा काम है"); true
            }
            containsAny(cmd, "bye", "अलविदा", "फिर मिलेंगे", "बाय") -> {
                speak("ठीक है @NAME@, फिर मिलेंगे! काम हो तो Hey दोस्त बोल देना, मैं यहीं हूँ"); true
            }
            containsAny(cmd, "शुभ प्रभात", "good morning", "सुप्रभात") -> {
                speak("शुभ प्रभात @NAME@! आपका दिन बहुत अच्छा जाए। बताओ, आज क्या काम है"); true
            }
            containsAny(cmd, "शुभ रात्रि", "good night", "सो जाओ") -> {
                speak("शुभ रात्रि @NAME@, आराम से सोओ। मैं जागकर सुनती रहूँगी, काम हो तो Hey दोस्त बोल देना"); true
            }
            isHelpIntent(cmd) -> { help(); true }
            containsAny(cmd, "तुम कौन", "तुम्हारा नाम", "your name") -> {
                speak("मैं आपकी दोस्त हूँ @NAME@, आपकी अपनी personal assistant"); true
            }
            (containsAny(cmd, "मेरा नाम") && containsAny(cmd, "है", "रखो", "बदलो")) ||
            (containsAny(cmd, "मुझे") && containsAny(cmd, "बोलो", "बुलाओ")) ||
            containsAny(cmd, "नाम बदलो", "नाम बदलकर", "नाम रखो") -> {
                val newName = extractName(cmd, listOf("मेरा नाम", "मुझे", "नाम बदलकर",
                    "नाम बदलो", "नाम रखो", "है", "बोलो", "बुलाओ", "रखो", "बदलो",
                    "कर दो", "करो", "अब से", "से"))
                if (newName.isBlank() || newName.length > 30) {
                    speak("@NAME@, नाम फिर से बोलो")
                } else {
                    saveName(newName)
                    speak("ठीक है $newName, अब मैं आपको $newName ही बोलूँगी!")
                }
                true
            }
            containsAny(cmd, "मेरा नाम") -> {
                speak(savedName()?.let { "आपका नाम $it है" } ?: "नाम अभी save नहीं है दोस्त"); true
            }
            containsAny(cmd, "joke", "चुटकुला", "हँसाओ", "हंसाओ") -> { joke(); true }
            containsAny(cmd, "battery", "बैटरी", "चार्ज कितना", "charge kitna", "battery kitni") -> { battery(); true }
            containsAny(cmd, "तारीख", "date", "आज कौन सा दिन", "कौन सा दिन", "tarikh", "aaj ka din") -> {
                val d = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale("hi", "IN")).format(java.util.Date())
                speak("आज $d है"); true
            }
            containsAny(cmd, "time", "समय", "कितने बजे", "kitne baje", "samay", "what is the time") -> {
                val now = java.text.SimpleDateFormat("h:mm a", Locale("hi", "IN")).format(java.util.Date())
                speak("अभी $now बजे हैं"); true
            }
            isAlarmTimerIntent(cmd) -> { handleAlarmTimer(cmd); true }
                        containsAny(cmd, "volume", "आवाज़", "आवाज", "sound") -> { volume(cmd); true }
            containsAny(cmd, "brightness", "रोशनी", "चमक") -> { brightness(cmd); true }
            containsAny(cmd, "camera", "कैमरा", "photo खींच", "फोटो") -> {
                try {
                    context.startActivity(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); speak("Camera खोल रहा हूँ")
                } catch (e: Exception) { speak("Camera खुल नहीं पाया") }
                true
            }
            containsAny(cmd, "wifi", "wi-fi", "वाईफाई", "वाई-फाई") -> {
                openSettings(Settings.ACTION_WIFI_SETTINGS, "Wi-Fi settings खोल रहा हूँ"); true
            }
            containsAny(cmd, "bluetooth", "ब्लूटूथ") -> {
                openSettings(Settings.ACTION_BLUETOOTH_SETTINGS, "Bluetooth settings खोल रहा हूँ"); true
            }
            containsAny(cmd, "notification", "नोटिफिकेशन") -> {
                val latest = DostNotificationListener.latest
                if (latest.isNullOrBlank()) speak("कोई notification नहीं है दोस्त")
                else speak("आखिरी notification: $latest")
                true
            }
            containsAny(cmd, "sms", "message भेज", "मैसेज भेज", "संदेश भेज") -> { sendSms(cmd); true }
            containsAny(cmd, "मौसम", "weather", "बारिश होगी", "तापमान", "mausam", "barish", "temperature") -> {
                speakWeather(cmd); true
            }
            // v5.6 NEWS GATE: headlines only on explicit news/score/
            // price words. A misheard command mentioning खेल/सोना
            // must never default to news.
            containsAny(cmd, "क्रिकेट", "cricket", "खेल", "sports", "मैच", "match") &&
                containsAny(cmd, "खबर", "समाचार", "news", "न्यूज़", "न्यूज",
                    "score", "स्कोर", "हाल", "जीता", "हारा") -> {
                speakNews("क्रिकेट खेल खबर"); true
            }
            containsAny(cmd, "शेयर", "sensex", "nifty", "सेंसेक्स", "निफ्टी",
                "सोना", "चांदी", "पेट्रोल", "डीज़ल", "बाज़ार", "बाजार") &&
                containsAny(cmd, "खबर", "समाचार", "news", "न्यूज़", "न्यूज",
                    "भाव", "price", "रेट", "rate", "कितना", "कितने") -> {
                speakNews(extractObject(cmd) + " भाव खबर"); true
            }
            containsAny(cmd, "उदास", "मन नहीं लग", "अकेला", "थक गया", "परेशान") -> {
                speak("अरे @NAME@, उदास मत हो, मैं हूँ ना आपकी दोस्त! थोड़ा पानी पियो, " +
                    "आराम करो। चाहो तो गाना चलाऊँ या कोई मज़ेदार बात सुनाऊँ?"); true
            }
            containsAny(cmd, "खुश हूँ", "बहुत खुश", "मज़ा आ गया", "मजा आ गया") -> {
                speak("वाह @NAME@, आपकी खुशी देखकर मुझे भी खुशी हुई! ऐसे ही हँसते रहो दोस्त"); true
            }
            containsAny(cmd, "बात करो", "बातें करो", "गपशप", "chat करो") -> {
                speak("हाँ @NAME@, बोलो ना! आज का दिन कैसा गया? दौड़ हुई, खाना खाया? मैं सुन रही हूँ"); true
            }
            containsAny(cmd, "खबर", "समाचार", "news", "न्यूज़", "न्यूज", "khabar", "samachar") -> {
                if (containsAny(cmd, "मेरा channel", "मेरा चैनल", "अपना झारखंड न्यूज़ channel", "अपना झारखंड न्यूज़ चैनल"))
                    openUrl("https://www.youtube.com/@ApnaJharkhandNewsOfficial",
                        "@NAME@, आपका अपना झारखंड न्यूज़ channel खोल रही हूँ")
                else speakNews(cmd)
                true
            }
            containsAny(cmd, "map", "मैप", "रास्ता", "directions", "कैसे जाऊँ", "कैसे जाऊं") -> {
                val place = extractName(cmd, listOf("map पर", "map", "मैप पर", "मैप", "रास्ता बताओ", "रास्ता",
                    "directions", "कैसे जाऊँ", "कैसे जाऊं", "कहाँ है", "कहां है", "खोलो", "दिखाओ"))
                if (place.isBlank()) speak("कहाँ का रास्ता बताऊँ, जगह का नाम बोलो")
                else openUrl("https://www.google.com/maps/search/" + Uri.encode(place),
                    "$place का map और रास्ता खोल रहा हूँ"); true
            }
            containsAny(cmd, "translate", "अनुवाद", "अंग्रेजी में", "अंग्रेज़ी में", "english में") -> {
                val q = extractName(cmd, listOf("translate करो", "translate", "अनुवाद करो", "अनुवाद",
                    "अंग्रेजी में", "अंग्रेज़ी में", "english में", "क्या कहते हैं", "बताओ"))
                if (q.isBlank()) speak("क्या English करके बताऊँ, बोलो दोस्त")
                else {
                    isAnswering = true; answeringSince = System.currentTimeMillis()
                    Thread {
                        val tr = try {
                            translateOnline(q, if (hasDevanagari(q)) "hi" else "en",
                                if (hasDevanagari(q)) "en" else "hi")
                        } catch (t: Throwable) { null }
                        isAnswering = false; answeringSince = 0L
                        if (tr != null) {
                            if (hasDevanagari(q)) speakEnglish(tr) else speak(tr)
                        } else speak("दोस्त, अनुवाद अभी नहीं हो पाया")
                    }.start()
                }; true
            }
            containsAny(cmd, "youtube", "यूट्यूब", "you tube") -> {
                val q = extractObject(cmd)
                if (q.isBlank()) openUrl("https://www.youtube.com", "YouTube खोल रहा हूँ")
                else searchWeb(q, youtube = true); true
            }
            containsAny(cmd, "website", "वेबसाइट", "google खोलो", "facebook", "फेसबुक",
                "instagram", "इंस्टाग्राम", "whatsapp web") -> {
                val site = when {
                    containsAny(cmd, "facebook", "फेसबुक") -> "https://www.facebook.com" to "Facebook खोल रहा हूँ"
                    containsAny(cmd, "instagram", "इंस्टाग्राम") -> "https://www.instagram.com" to "Instagram खोल रहा हूँ"
                    containsAny(cmd, "whatsapp web") -> "https://web.whatsapp.com" to "WhatsApp Web खोल रहा हूँ"
                    else -> "https://www.google.com" to "Google खोल रहा हूँ"
                }
                openUrl(site.first, site.second); true
            }
            containsAny(cmd, "youtube पर", "youtube में") && containsAny(cmd, "search", "ढूंढ", "ढूँढ", "देख") -> {
                val q = extractObject(cmd)
                searchWeb(q, youtube = true); true
            }
            containsAny(cmd, "search", "google पर", "ढूंढ", "ढूँढ", "dhundo", "google par", "google karo") -> {
                val q = extractObject(cmd)
                searchWeb(q, youtube = false); true
            }
            else -> { answerQuestion(cmd); true }
        }
    }


    /** v5.7 (Manish 28 Dec): Google hears "सतीश के पास call करो" as
     *  "सतीश के पास अनुसार करो". अनुसार/अनुसर/अनुसा/अनसार after
     *  के पास/को + करो is a call mishearing, never "according to".
     *  Legit "नियम के अनुसार करो" (no के पास/को before) untouched. */
    private fun repairCallMishear(cmd: String): String {
        var c = cmd
        val mis = "(?:अनुसार|अनुसर|अनुसा|अनसार|अनुसारो|अनुसारी|काल|कोल|कौल)"
        c = c.replace(Regex("(के पास|को|ke paas|ko)\\s+$mis(\\s+(?:करो|कर|लगाओ|लगा|karo|kar))?"),
            "$1 कॉल करो")
        // "<name> अनुसार करो" with no rule/law context
        if (!containsAny(c, "नियम", "कानून", "कहने", "बात के", "order", "आदेश"))
            c = c.replace(Regex("\\s$mis\\s+(करो|कर|लगाओ)$"), " कॉल करो")
        return c.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Nagpuri/Khortha (झारखंड local) command words -> Hindi equivalents.
     * Google hi-IN hears these in Devanagari; parser then understands.
     */
    private fun normalizeLocal(input: String): String {
        var c = " " + input + " "
        val map = listOf(
            "खोल दे" to "खोलो", "खोल द" to "खोलो", "खोलइ" to "खोलो",
            "बंद कर दे" to "बंद करो", "बन्द कर" to "बंद करो",
            "बुझाव" to "बंद करो", "बुझा दे" to "बंद करो", "बुझाइ" to "बंद करो",
            "चालू कर दे" to "चालू करो", "जराव" to "चालू करो",
            "जरा दे" to "चालू करो", "जराइ" to "चालू करो",
            "फोन लगाव" to "कॉल करो", "फोन लगा दे" to "कॉल करो",
            "कॉल कर दे" to "कॉल करो", "कॉल लगाव" to "कॉल करो",
            "बात कराव" to "बात कराओ", "सुनाव" to "सुनाओ",
            "बताव" to "बताओ", "देखाव" to "दिखाओ", "बजाव" to "बजाओ",
            "चलाव" to "चलाओ", "लगाव" to "लगाओ", "कर दे" to "करो",
            "कइसे" to "कैसे", "कखन" to "कब", "कउन" to "कौन",
            "केकर" to "किसका", "कहाँ" to "कहाँ", "खबर सुनाव" to "खबर सुनाओ")
        for ((k, v) in map) c = c.replace(k, v)
        return c.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Convert common Hindi, English and Hinglish command-word variants to
     * the canonical forms already understood by the command handlers.
     * This is phrase-aware: it does not rewrite a contact name or treat
     * standalone "पास" as a person/action.
     */
    private fun normalizeCommandWords(input: String): String {
        var c = " $input "
        val aliases = listOf(
            // Call / phone
            "कॉल कर दो" to "कॉल करो", "कॉल कर दीजिए" to "कॉल करो",
            "कॉल करिए" to "कॉल करो", "कॉल रहा करो" to "कॉल करो",
            "कॉल लगा दो" to "कॉल लगाओ", "कॉल लगाइए" to "कॉल लगाओ",
            "फोन कर दो" to "फोन करो", "फ़ोन कर दो" to "फोन करो",
            "फोन लगा दो" to "फोन लगाओ", "फ़ोन लगा दो" to "फोन लगाओ",
            "फोन लगाइए" to "फोन लगाओ", "फ़ोन लगाइए" to "फोन लगाओ",
            "फोन करा दो" to "फोन करो", "फोन कराओ" to "फोन करो",
            "बात करा दो" to "बात कराओ", "बात करवा दो" to "बात कराओ",
            "call kar do" to "call karo", "call kar dijiye" to "call karo",
            "call laga do" to "call lagao", "phone kar do" to "phone karo",
            "phone laga do" to "phone lagao",
            // Open / close / start / stop
            "ओपन कर दो" to "खोलो", "ओपन करो" to "खोलो",
            "खोल दीजिए" to "खोलो", "खोल देना" to "खोलो",
            "बंद कर दो" to "बंद करो", "बन्द कर दो" to "बंद करो",
            "बंद कर दीजिए" to "बंद करो", "बन्द कर दीजिए" to "बंद करो",
            "चालू कर दो" to "चालू करो", "चालू कर दीजिए" to "चालू करो",
            "ऑन कर दो" to "ऑन करो", "ऑफ कर दो" to "ऑफ करो",
            "रोक दो" to "रुको", "बंद हो जाओ" to "बंद करो",
            "open karo" to "खोलो", "open kar do" to "खोलो",
            "close karo" to "बंद करो", "close kar do" to "बंद करो",
            "turn on" to "on", "turn off" to "off",
            // Search / play / show / send / read
            "ढूँढो" to "ढूंढो", "ढूंढ कर बताओ" to "search",
            "खोज करो" to "search", "सर्च करो" to "search",
            "बजा दो" to "बजाओ", "चला दो" to "चलाओ",
            "प्ले कर दो" to "प्ले करो", "play kar do" to "play karo",
            "दिखा दो" to "दिखाओ", "बता दो" to "बताओ",
            "भेज दो" to "भेजो", "सेंड कर दो" to "send karo",
            "पढ़कर सुनाओ" to "पढ़ो", "पढ़ के सुनाओ" to "पढ़ो",
            "read out" to "read"
        )
        for ((from, to) in aliases.sortedByDescending { it.first.length }) {
            c = c.replace(from, to)
        }
        return c.replace(Regex("\\s+"), " ").trim()
    }

    /** True if any token in cmd is within edit-distance 1 of a keyword. */
    private fun fuzzyHas(cmd: String, vararg keywords: String): Boolean {
        val tokens = cmd.split(" ").filter { it.isNotBlank() }
        return tokens.any { t -> keywords.any { k ->
            t == k || (k.length >= 3 && t.contains(k)) ||
            (t.length >= 3 && k.contains(t)) ||
            (k.length >= 3 && levenshtein(t, k) <= 1) ||
            (k.length >= 6 && levenshtein(t, k) <= 2) } }
    }

    /** v3.9: call intent ONLY with an explicit call word. No explicit
     *  word = never call, never ask whom to call. */
    private fun hasExplicitCall(cmd: String): Boolean {
        val tokens = cmd.split(" ").filter { it.isNotBlank() }
        if (tokens.any { it == "कॉल" || it == "call" || it == "डायल" || it == "dial" })
            return true
        return containsAny(cmd,
            "कॉल करो", "कॉल कर", "कॉल लगाओ", "कॉल लगा", "call karo", "call kar",
            "call lagao", "फोन लगाओ", "फ़ोन लगाओ", "फोन लगा", "फोन करो",
            "फ़ोन करो", "phone lagao", "phone laga", "phone karo", "phone kar",
            "डायल करो", "dial karo")
    }

    /** v5.6 strong call phrase: call word (incl. common mishears
     *  काल/कोल/कौल/फॉन) paired with करो/कर/लगाओ or के पास/को.
     *  "प्रधानमंत्री कौन है" has no such pairing, so it can never
     *  become a call; "Sikandar Adav के पास कॉल करो" always does. */
    private fun hasStrongCallPhrase(cmd: String): Boolean {
        val tokens = cmd.split(" ").filter { it.isNotBlank() }
        val callWords = setOf("कॉल", "call", "काल", "कोल", "कौल",
            "फोन", "फ़ोन", "phone", "फॉन", "डायल", "dial",
            "अनुसार", "अनुसर", "अनुसा", "अनसार", "बात")
        val verbs = setOf("करो", "कर", "करदो", "कराओ", "करवा", "लगाओ", "लगा", "लगादो",
            "karo", "kar", "karao", "lagao", "laga")
        for (i in tokens.indices) {
            if (tokens[i] !in callWords) continue
            val prev = tokens.getOrNull(i - 1)
            val next = tokens.getOrNull(i + 1)
            if (next in verbs) return true
            if (prev == "पास" || prev == "को" || prev == "ko" || prev == "से" || prev == "se") return true
            if (i == 0 && tokens.size >= 2) return true // "call Satish"
        }
        return hasExplicitCall(cmd)
    }

    /** Real question form — never a call even with a call-like word. */
    private fun isQuestionForm(cmd: String): Boolean =
        containsAny(cmd, "कौन है", "कौन हैं", "क्या है", "कब है",
            "कहाँ है", "कहां है", "कैसे है", "क्यों है", "who is",
            "what is") || containsAny(cmd, "प्रधानमंत्री", "मुख्यमंत्री",
            "राष्ट्रपति", "prime minister", "chief minister", "president")

    /** Question words / GK topics. Checked BEFORE contact matching. */
    private fun isQuestion(cmd: String): Boolean {
        if (hasExplicitCall(cmd) && !containsAny(cmd,
                "प्रधानमंत्री", "मुख्यमंत्री", "राष्ट्रपति", "prime minister",
                "chief minister", "president")) {
            // "सतीश को कॉल करो" is a command, not a question, even though
            // it may contain क्या/कौन as filler. GK topics above still win:
            // "प्रधानमंत्री कौन है" can never become a call.
            if (!containsAny(cmd, "कौन है", "कौन हैं", "क्या है", "कब है",
                    "कहाँ है", "कहां है", "कैसे है", "क्यों है")) return false
        }
        return containsAny(cmd,
            "कौन", "क्या", "कब", "कहाँ", "कहां", "कैसे", "क्यों", "कितना",
            "कितने", "किसका", "किसकी", "कौन सा", "प्रधानमंत्री", "प्रधान मंत्री",
            "मुख्यमंत्री", "राष्ट्रपति", "राजधानी", "prime minister",
            "chief minister", "president", "who is", "what is", "when is",
            "where is", "why is", "how is", "बताओ", "बता दो", "जानकारी")
    }

    /** Famous people / GK topics are never contacts. */
    private fun isFamousName(name: String): Boolean = containsAny(name,
        "मोदी", "नरेंद्र", "नरेन्द्र", "हेमंत", "सोरेन", "मुर्मू", "द्रौपदी",
        "प्रधानमंत्री", "मुख्यमंत्री", "राष्ट्रपति", "modi", "hemant", "soren",
        "murmu", "nitish", "नीतीश", "योगी", "yogi")

    /**
     * Best-guess intent when exact phrases may have been misheard.
     * e.g. "Satish Verma को <garbage> call करो" -> call Satish Verma.
     * Returns true if handled, null to fall through to exact matching.
     */
    private fun fuzzyIntent(cmd: String): Boolean? {
        // Vosk often hears कॉल as काल/कोल/कौल, फोन as फॉन. "सतीश के पास
        // कॉल" (even misheard) MUST place the call (Manish, 27 Dec 2026).
        // v3.9: explicit call words ONLY. काल/कोल/कौल (कौन mishears),
        // के पास, बात करो etc. must NEVER start a call.
        val callWord = hasExplicitCall(cmd)
        if (callWord) {
            val name = extractCallName(cmd)
            if (name.isNotBlank() && name.split(" ").any { it.length >= 2 }) {
                callContact(name, cmd); return true
            }
            // Name extraction failed: spot a contact name inside the words.
            spotContactName(cmd)?.let { callContact(it, cmd); return true }
        }
        if (containsAny(cmd, "whatsapp", "whats app", "व्हाट्सएप", "वाट्सएप",
                "व्हाट्सअप", "वॉट्सएप", "वाट्सप")) {
            openApp("whatsapp"); return true
        }
        if (fuzzyHas(cmd, "youtube", "यूट्यूब", "यूटूब", "यूटयुब")) {
            val q = extractObject(cmd)
            if (q.isBlank()) openUrl("https://www.youtube.com", "@NAME@, YouTube खोल रही हूँ")
            else searchWeb(q, youtube = true)
            return true
        }
        if (fuzzyHas(cmd, "torch", "टॉर्च", "टार्च", "flashlight", "फ्लैशलाइट", "लाइट", "बत्ती")) {
            torchCommand(cmd); return true
        }
        if (fuzzyHas(cmd, "back", "बैक") && fuzzyHas(cmd, "करो", "karo", "कर", "जाओ")) {
            navigate("back"); return true
        }
        return null
    }

    // ---------------- News headlines (v3.3) ----------------
    // Google News RSS (Hindi), scope from Manish's words: बिरनी / गिरिडीह /
    // झारखंड / भारत / दुनिया, or any topic. Speaks top 3-4 headlines.

    /**
     * Weather spoken aloud (Jarvis-style), not a browser page.
     * Open-Meteo free API, no key: geocode place (default Giridih),
     * current temperature + condition + today's rain chance.
     */
    private fun speakWeather(cmd: String) {
        var place = extractObject(cmd, listOf("मौसम", "weather", "mausam",
            "बारिश", "तापमान", "temperature", "कैसा", "है", "आज", "aaj",
            "बताओ", "batao", "होगी", "का", "की"))
        if (place.isBlank() || containsAny(place, "गिरिडीह", "giridih"))
            place = "Giridih"
        isAnswering = true; answeringSince = System.currentTimeMillis()
        Thread {
            var answer: String? = null
            try {
                val geo = httpGet("https://geocoding-api.open-meteo.com/v1/search?name=" +
                    Uri.encode(place) + "&count=1&language=hi&format=json")
                val first = geo?.let { JSONObject(it).optJSONArray("results")
                    ?.optJSONObject(0) }
                val lat = first?.optDouble("latitude", 24.18) ?: 24.18
                val lon = first?.optDouble("longitude", 86.30) ?: 86.30
                val name = first?.optString("name")?.takeIf { it.isNotBlank() } ?: place
                val fc = httpGet("https://api.open-meteo.com/v1/forecast?latitude=$lat" +
                    "&longitude=$lon&current=temperature_2m,weather_code" +
                    "&daily=temperature_2m_max,temperature_2m_min," +
                    "precipitation_probability_max&timezone=Asia%2FKolkata&forecast_days=1")
                if (fc != null) {
                    val root = JSONObject(fc)
                    val cur = root.optJSONObject("current")
                    val daily = root.optJSONObject("daily")
                    val temp = cur?.optDouble("temperature_2m")?.toInt()
                    val code = cur?.optInt("weather_code", -1) ?: -1
                    val cond = when (code) {
                        0 -> "आसमान साफ़ है"
                        1, 2 -> "हलके बादल हैं"
                        3 -> "बादल छाए हैं"
                        45, 48 -> "कोहरा है"
                        51, 53, 55, 56, 57 -> "हलकी बूंदाबांदी है"
                        61, 63, 65, 66, 67, 80, 81, 82 -> "बारिश हो रही है"
                        71, 73, 75, 77, 85, 86 -> "बर्फ़ पड़ रही है"
                        95, 96, 99 -> "गरज के साथ बारिश है"
                        else -> "मौसम सामान्य है"
                    }
                    val maxT = daily?.optJSONArray("temperature_2m_max")
                        ?.optDouble(0)?.toInt()
                    val minT = daily?.optJSONArray("temperature_2m_min")
                        ?.optDouble(0)?.toInt()
                    val rain = daily?.optJSONArray("precipitation_probability_max")
                        ?.optInt(0)
                    if (temp != null) {
                        answer = "$name में अभी $temp डिग्री है, $cond।" +
                            (if (maxT != null && minT != null)
                                " आज ज़्यादा से ज़्यादा $maxT और कम से कम $minT डिग्री रहेगा।"
                             else "") +
                            (if (rain != null) " बारिश की संभावना $rain प्रतिशत है।" else "")
                    }
                }
            } catch (t: Throwable) { answer = null }
            finally { isAnswering = false; answeringSince = 0L }
            speak(answer ?: if (hasInternet())
                "दोस्त, मौसम अभी नहीं मिल पाया, थोड़ी देर में फिर पूछो"
                else "दोस्त, phone में internet नहीं चल रहा, इसलिए मौसम नहीं ला पाई")
        }.start()
    }

    private fun speakNews(cmd: String) {
        val (query, label) = when {
            containsAny(cmd, "बिरनी", "birni") -> "बिरनी गिरिडीह" to "बिरनी-गिरिडीह"
            containsAny(cmd, "गिरिडीह", "giridih") -> "गिरिडीह झारखंड" to "गिरिडीह"
            containsAny(cmd, "झारखंड", "jharkhand") -> "झारखंड" to "झारखंड"
            containsAny(cmd, "दुनिया", "विदेश", "world", "वर्ल्ड", "अंतरराष्ट्रीय") ->
                "दुनिया अंतरराष्ट्रीय" to "दुनिया"
            containsAny(cmd, "भारत", "इंडिया", "india", "देश") -> "भारत" to "भारत"
            else -> {
                val topic = extractName(cmd, listOf("खबर", "समाचार", "news", "न्यूज़", "न्यूज",
                    "khabar", "samachar", "क्या है", "क्या चल रहा है", "चल रहा है", "बताओ",
                    "सुनाओ", "आज की", "आज", "की", "का", "में", "पर"))
                if (topic.isBlank()) "" to "आज" else topic to topic
            }
        }
        isAnswering = true; answeringSince = System.currentTimeMillis()
        Thread {
            var headlines: List<String> = emptyList()
            try {
                // Multiple sources + retry: answer MUST come (Manish).
                headlines = fetchHeadlines(query)
                if (headlines.isEmpty()) headlines = fetchHeadlines(query) // retry
                if (headlines.isEmpty() && query.isNotBlank())
                    headlines = fetchHeadlines("") // fallback: top India news
                if (headlines.isEmpty()) headlines = bbcHeadlines()
            } catch (t: Throwable) { headlines = emptyList() }
            finally { isAnswering = false; answeringSince = 0L }
            // ALWAYS speak something — never silence.
            if (headlines.isEmpty())
                speak(if (hasInternet()) "दोस्त, अभी खबरें नहीं मिल पाईं, थोड़ी देर में फिर पूछो"
                      else "दोस्त, phone में internet नहीं चल रहा, इसलिए खबरें नहीं ला पाई")
            else speak("@NAME@, $label की बड़ी खबरें सुनो: " +
                headlines.mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("। "))
        }.start()
    }

    private fun parseRssTitles(xml: String): List<String> {
        val titles = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()
        return titles.drop(1).map { raw ->
            raw.replace("<![CDATA[", "").replace("]]>", "")
                .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">")
                .substringBeforeLast(" - ").trim()
        }.filter { it.length >= 15 && !it.contains("Google समाचार") }.distinct().take(4)
    }

    private fun fetchHeadlines(query: String): List<String> {
        val url = if (query.isBlank())
            "https://news.google.com/rss?hl=hi&gl=IN&ceid=IN:hi"
        else
            "https://news.google.com/rss/search?q=" + Uri.encode(query) +
                "&hl=hi&gl=IN&ceid=IN:hi"
        val xml = httpGet(url) ?: return emptyList()
        return parseRssTitles(xml)
    }

    private fun bbcHeadlines(): List<String> {
        val xml = httpGet("https://feeds.bbci.co.uk/hindi/rss.xml") ?: return emptyList()
        return parseRssTitles(xml)
    }

    private fun hasInternet(): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
            as android.net.ConnectivityManager
        val net = cm.activeNetwork
        val caps = if (net == null) null else cm.getNetworkCapabilities(net)
        caps != null && caps.hasCapability(
            android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (e: Exception) { true }

    // ---------------- Internet Q&A (v3.3) ----------------
    // Any utterance that is not a device command is treated as a question.
    // Offline GK first (instant), then Hindi Wikipedia, then DuckDuckGo /
    // English Wikipedia. Answer is 1-2 short sentences. Errors are ONE
    // short sentence, never an examples lecture (Manish, 27 Dec 2026).

    /** Study topics (class 10/11/12): physics/chemistry/maths/biology/
     *  history/geography words. These are questions even without क्या. */
    private fun isStudyTopic(cmd: String): Boolean = containsAny(cmd,
        "नियम", "सिद्धांत", "सूत्र", "परिभाषा", "समझाओ", "समझाइए",
        "physics", "भौतिक", "chemistry", "रसायन", "biology", "जीव विज्ञान",
        "गणित", "maths", "math", "इतिहास", "history", "भूगोल", "geography",
        "अध्याय", "chapter", "कक्षा", "class 10", "class 11", "class 12",
        "दसवीं", "ग्यारहवीं", "बारहवीं", "वेग", "त्वरण", "बल ", "ऊर्जा",
        "परमाणु", "कोशिका", "प्रकाश संश्लेषण", "त्रिभुज", "समीकरण",
        "formula", "definition", "explain", "न्यूटन", "newton", "ओम का",
        "गुरुत्वाकर्षण", "विद्युत", "चुंबक", "अम्ल", "क्षार", "तत्व",
        "यौगिक", "विकासवाद", "संविधान", "मौलिक अधिकार")

    private fun answerQuestion(cmd: String, english: Boolean = false) {
        val q = cmd.trim()
        if (q.length < 3) { speak("समझ नहीं आया दोस्त, फिर से बोलो"); return }
        val local = offlineAnswer(q) ?: studyAnswer(q)
        if (local != null) {
            if (!english) { speak(local); return }
            isAnswering = true; answeringSince = System.currentTimeMillis()
            Thread {
                val tr = try { translateOnline(local, "hi", "en") }
                    catch (t: Throwable) { null }
                isAnswering = false; answeringSince = 0L
                if (tr != null) speakEnglish(tr) else speak(local)
            }.start()
            return
        }
        val study = isStudyTopic(q) || containsAny(q, "क्यों होता", "कैसे होता",
            "कैसे काम करता", "फर्क", "अंतर")
        isAnswering = true; answeringSince = System.currentTimeMillis()
        // No wait/processing phrase: answer directly when ready.
        Thread {
            var answer: String? = null
            try {
                // Many fallbacks + retry: answer MUST come (Manish:
                // "बताना ही होगा, ये नहीं कि नहीं बता पाऊंगा"). Study
                // questions get a longer spoken answer (5 sentences).
                val topic = cleanQuestion(q)
                val sentences = if (study) 5 else 2
                val maxChars = if (study) 650 else 240
                answer = if (english) {
                    geminiAnswer(q, study, english = true)
                        ?: wikiAnswer("en", topic, sentences, maxChars)
                        ?: duckAnswer(q, maxChars)
                } else {
                    // Hindi reply only: English web text is translated
                    // to Hindi first, never spoken in English.
                    geminiAnswer(q, study)
                        ?: wikiAnswer("hi", topic, sentences, maxChars)
                        ?: wikiAnswer("hi", q, sentences, maxChars)
                        ?: ensureHindi(duckAnswer(q, maxChars))
                        ?: ensureHindi(duckLiteAnswer(q, maxChars))
                        ?: ensureHindi(wikiAnswer("en", topic, sentences, maxChars))
                        ?: ensureHindi(googleSnippet(q))
                }
            } catch (t: Throwable) { answer = null }
            finally { isAnswering = false; answeringSince = 0L }
            // ALWAYS speak something — never silence, never a bare
            // "समझ नहीं आया" for a real question.
            if (answer != null) {
                if (english) speakEnglish(answer) else speak(answer)
            }
            else if (!hasInternet())
                speak("दोस्त, phone में internet नहीं चल रहा, इसलिए जवाब नहीं ला पाई")
            else {
                speak("दोस्त, बोलकर जवाब नहीं मिला, screen पर search खोल दिया है, वहाँ जवाब दिखेगा" +
                    aiKeyHintOnce())
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://www.google.com/search?q=" +
                            Uri.encode(q) + "&hl=hi"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {}
            }
        }.start()
    }

    /** Offline study answers: common class 10/11/12 formulas and
     *  definitions, instant even without internet. */
    private fun studyAnswer(q: String): String? {
        val table = listOf(
            listOf("न्यूटन का पहला", "न्यूटन का प्रथम", "जड़त्व") to
                "न्यूटन का पहला नियम: कोई वस्तु अपनी अवस्था में तब तक रहती है जब तक उस पर बाहरी बल न लगे। इसे जड़त्व का नियम भी कहते हैं।",
            listOf("न्यूटन का दूसरा", "न्यूटन का द्वितीय") to
                "न्यूटन का दूसरा नियम: बल बराबर द्रव्यमान गुणा त्वरण, यानी F बराबर m गुणा a।",
            listOf("न्यूटन का तीसरा", "न्यूटन का तृतीय", "क्रिया प्रतिक्रिया") to
                "न्यूटन का तीसरा नियम: हर क्रिया के बराबर और विपरीत दिशा में प्रतिक्रिया होती है।",
            listOf("ओम का नियम", "ohm") to
                "ओम का नियम: वोल्टेज बराबर धारा गुणा प्रतिरोध, यानी V बराबर I गुणा R।",
            listOf("प्रकाश की गति", "रोशनी की गति", "light की speed") to
                "प्रकाश की गति निर्वात में 3 लाख किलोमीटर प्रति सेकंड होती है।",
            listOf("ध्वनि की गति", "आवाज़ की गति", "आवाज की गति", "sound की speed") to
                "हवा में ध्वनि की गति करीब 343 मीटर प्रति सेकंड होती है।",
            listOf("पाइथागोरस") to
                "पाइथागोरस प्रमेय: समकोण त्रिभुज में कर्ण का वर्ग बराबर बाकी दो भुजाओं के वर्गों का योग होता है।",
            listOf("वृत्त का क्षेत्रफल") to
                "वृत्त का क्षेत्रफल बराबर पाई गुणा त्रिज्या का वर्ग होता है।",
            listOf("वृत्त की परिधि") to
                "वृत्त की परिधि बराबर 2 गुणा पाई गुणा त्रिज्या होती है।",
            listOf("त्रिभुज का क्षेत्रफल") to
                "त्रिभुज का क्षेत्रफल बराबर आधा गुणा आधार गुणा ऊँचाई होता है।",
            listOf("त्रिभुज के कोण") to
                "त्रिभुज के तीनों कोणों का योग 180 डिग्री होता है।",
            listOf("साधारण ब्याज") to
                "साधारण ब्याज बराबर मूलधन गुणा दर गुणा समय भाग 100 होता है।",
            listOf("चक्रवृद्धि ब्याज") to
                "चक्रवृद्धि ब्याज में हर साल ब्याज मूलधन में जुड़ जाता है, इसलिए अगले साल ब्याज बढ़े हुए धन पर लगता है।",
            listOf("गति का सूत्र", "चाल का सूत्र", "वेग का सूत्र") to
                "चाल बराबर दूरी भाग समय होती है।",
            listOf("घनत्व") to
                "घनत्व बराबर द्रव्यमान भाग आयतन होता है। पानी का घनत्व 1000 किलोग्राम प्रति घन मीटर है।",
            listOf("दाब का सूत्र", "दाब क्या") to
                "दाब बराबर बल भाग क्षेत्रफल होता है, इसकी इकाई पास्कल है।",
            listOf("कार्य का सूत्र", "कार्य क्या") to
                "कार्य बराबर बल गुणा विस्थापन होता है, इसकी इकाई जूल है।",
            listOf("शक्ति का सूत्र", "शक्ति क्या") to
                "शक्ति बराबर कार्य भाग समय होती है, इसकी इकाई वाट है।",
            listOf("गतिज ऊर्जा") to
                "गतिज ऊर्जा बराबर आधा गुणा द्रव्यमान गुणा वेग का वर्ग होती है।",
            listOf("स्थितिज ऊर्जा") to
                "स्थितिज ऊर्जा बराबर द्रव्यमान गुणा गुरुत्वीय त्वरण गुणा ऊँचाई होती है।",
            listOf("गुरुत्वाकर्षण") to
                "गुरुत्वाकर्षण वह बल है जिससे पृथ्वी हर वस्तु को अपनी ओर खींचती है। गुरुत्वीय त्वरण करीब 9.8 मीटर प्रति सेकंड वर्ग है।",
            listOf("परावर्तन") to
                "प्रकाश का किसी सतह से टकराकर वापस लौटना परावर्तन कहलाता है। आपतन कोण बराबर परावर्तन कोण होता है।",
            listOf("अपवर्तन") to
                "प्रकाश का एक माध्यम से दूसरे माध्यम में जाते समय मुड़ना अपवर्तन कहलाता है, जैसे पानी में डूबी छड़ टेढ़ी दिखती है।",
            listOf("अम्ल क्या", "अम्ल की परिभाषा") to
                "अम्ल वह पदार्थ है जिसका pH 7 से कम होता है और जो नीले लिटमस को लाल कर देता है, जैसे नींबू का रस।",
            listOf("क्षार क्या", "क्षार की परिभाषा") to
                "क्षार वह पदार्थ है जिसका pH 7 से ज़्यादा होता है और जो लाल लिटमस को नीला कर देता है, जैसे साबुन।",
            listOf("ph क्या", "पीएच") to
                "pH पैमाना 0 से 14 तक होता है। 7 से कम अम्लीय, 7 उदासीन और 7 से ज़्यादा क्षारीय होता है।",
            listOf("परमाणु क्या", "परमाणु की परिभाषा") to
                "परमाणु पदार्थ का सबसे छोटा कण है, जिसमें प्रोटॉन, न्यूट्रॉन और इलेक्ट्रॉन होते हैं।",
            listOf("कोशिका क्या", "कोशिका की परिभाषा") to
                "कोशिका जीव की सबसे छोटी इकाई है। सभी जीव कोशिकाओं से बने होते हैं।",
            listOf("प्रकाश संश्लेषण", "photosynthesis") to
                "प्रकाश संश्लेषण में पौधे सूर्य के प्रकाश, पानी और कार्बन डाइऑक्साइड से अपना भोजन बनाते हैं और ऑक्सीजन छोड़ते हैं।",
            listOf("dna", "डीएनए") to
                "DNA वह अणु है जिसमें जीव के आनुवंशिक गुण छिपे होते हैं, यह कोशिका के केंद्रक में होता है।",
            listOf("पानी का सूत्र", "जल का सूत्र", "h2o") to
                "पानी का रासायनिक सूत्र H2O है, यानी दो हाइड्रोजन और एक ऑक्सीजन परमाणु।",
            listOf("कार्बन डाइऑक्साइड का सूत्र", "co2") to
                "कार्बन डाइऑक्साइड का सूत्र CO2 है।",
            listOf("sin 30", "साइन 30") to "sin 30 डिग्री बराबर आधा, यानी 0.5 होता है।",
            listOf("cos 60", "कॉस 60") to "cos 60 डिग्री बराबर आधा, यानी 0.5 होता है।",
            listOf("tan 45", "टैन 45") to "tan 45 डिग्री बराबर 1 होता है।",
            listOf("द्विघात समीकरण", "quadratic") to
                "द्विघात समीकरण ax वर्ग जमा bx जमा c बराबर 0 का हल श्रीधराचार्य सूत्र से निकलता है: x बराबर ऋण b जमा-घटा वर्गमूल b वर्ग घटा 4ac, भाग 2a।",
            listOf("(a+b)", "a जमा b का वर्ग", "a plus b का वर्ग") to
                "a जमा b का वर्ग बराबर a वर्ग जमा 2ab जमा b वर्ग होता है।",
            listOf("संविधान कब", "संविधान लागू") to
                "भारत का संविधान 26 जनवरी 1950 को लागू हुआ था।",
            listOf("स्वतंत्रता कब", "आजादी कब", "आज़ादी कब") to
                "भारत 15 अगस्त 1947 को स्वतंत्र हुआ था।",
            listOf("मौलिक अधिकार") to
                "भारतीय संविधान में 6 मौलिक अधिकार हैं: समानता, स्वतंत्रता, शोषण के विरुद्ध, धार्मिक स्वतंत्रता, सांस्कृतिक-शैक्षणिक और संवैधानिक उपचार का अधिकार।",
            listOf("आवर्त सारणी") to
                "आवर्त सारणी में तत्वों को उनके परमाणु क्रमांक के बढ़ते क्रम में रखा गया है। इसमें 18 समूह और 7 आवर्त हैं।",
            listOf("विद्युत धारा क्या", "धारा क्या") to
                "विद्युत धारा आवेश के प्रवाह की दर है, इसकी इकाई एम्पीयर है।",
            listOf("तरंगदैर्ध्य", "आवृत्ति का सूत्र") to
                "तरंग की चाल बराबर आवृत्ति गुणा तरंगदैर्ध्य होती है।")
        for ((keys, answer) in table)
            if (keys.any { q.contains(it) }) return answer
        return null
    }

    /** Last-resort: Google search page snippet text. */
    private fun googleSnippet(q: String): String? {
        val html = httpGet("https://www.google.com/search?q=" + Uri.encode(q) +
            "&hl=hi") ?: return null
        val text = html.replace(Regex("<script.*?</script>", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("<style.*?</style>", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace(Regex("\\s+"), " ").trim()
        // Find a sentence mentioning a query word, decent length.
        val words = q.split(" ").filter { it.length >= 4 }
        val sentences = text.split(Regex("(?<=[।.!?])\\s+"))
        val hit = sentences.firstOrNull { sent ->
            sent.length in 30..220 && words.any { sent.contains(it) } &&
            !sent.contains("Google") && !sent.contains("कुकी") }
        return shortAnswer(hit)
    }

    private fun offlineAnswer(q: String): String? {
        // Fuzzy: one misheard word must not kill the answer. प्रधानमंत्री
        // alone (even as प्रधान मंत्री / परधानमंत्री) is enough.
        val pm = containsAny(q, "प्रधानमंत्री", "प्रधान मंत्री", "परधानमंत्री",
            "परधान मंत्री", "prime minister", "पीएम") ||
            (fuzzyHas(q, "प्रधानमंत्री", "प्रधान") && fuzzyHas(q, "मंत्री", "मन्त्री"))
        if (pm) return "भारत के प्रधानमंत्री नरेंद्र मोदी हैं"
        if (containsAny(q, "राष्ट्रपति", "president") || fuzzyHas(q, "राष्ट्रपति"))
            return "भारत की राष्ट्रपति द्रौपदी मुर्मू हैं"
        if (containsAny(q, "मुख्यमंत्री", "chief minister") || fuzzyHas(q, "मुख्यमंत्री"))
            return when {
                containsAny(q, "बिहार", "bihar") -> "बिहार के मुख्यमंत्री नीतीश कुमार हैं"
                containsAny(q, "उत्तर प्रदेश", "यूपी", "up ") ->
                    "उत्तर प्रदेश के मुख्यमंत्री योगी आदित्यनाथ हैं"
                else -> "झारखंड के मुख्यमंत्री हेमंत सोरेन हैं"
            }
        if (containsAny(q, "हेमंत सोरेन", "hemant soren"))
            return "हेमंत सोरेन झारखंड के मुख्यमंत्री हैं"
        if (containsAny(q, "नरेंद्र मोदी", "नरेन्द्र मोदी", "narendra modi") ||
            (containsAny(q, "मोदी", "modi") && containsAny(q, "कौन", "who")))
            return "नरेंद्र मोदी भारत के प्रधानमंत्री हैं"
        if (containsAny(q, "राजधानी", "capital")) return when {
            containsAny(q, "झारखंड", "jharkhand") -> "झारखंड की राजधानी रांची है"
            containsAny(q, "बिहार", "bihar") -> "बिहार की राजधानी पटना है"
            else -> "भारत की राजधानी नई दिल्ली है"
        }
        return when {
            containsAny(q, "राष्ट्रीय गान", "national anthem") ->
                "भारत का राष्ट्रीय गान जन गण मन है"
            containsAny(q, "राष्ट्रीय पशु", "national animal") ->
                "भारत का राष्ट्रीय पशु बंगाल टाइगर है"
            containsAny(q, "राष्ट्रीय पक्षी", "national bird") ->
                "भारत का राष्ट्रीय पक्षी मोर है"
            containsAny(q, "मुद्रा", "currency") -> "भारत की मुद्रा रुपया है"
            else -> null
        }
    }

    /** Strip question words so Wikipedia search gets the topic. */
    private fun cleanQuestion(q: String): String {
        var t = " $q "
        val drop = listOf("कौन है", "कौन हैं", "कौन था", "क्या है", "क्या हैं", "कब हुआ",
            "कब है", "कहाँ है", "कहां है", "कैसे है", "कितना है", "कितने हैं",
            "बताओ", "बताइए", "बता", "मुझे", "दोस्त", "please", "who is", "what is",
            "समझाओ", "समझाइए", "परिभाषा", "का सूत्र", "सूत्र", "क्या होता है",
            "किसे कहते हैं", "कहते हैं", "explain", "definition of",
            "when is", "where is", "tell me", "के बारे में")
        for (w in drop) t = t.replace(" $w ", " ")
        return t.replace(Regex("\\s+"), " ").trim().ifBlank { q }
    }


    // ---------------- Free AI brain: Gemini (v4.4) ----------------
    // Key is the USER's own free key from Google AI Studio, pasted in
    // the app, stored only in this phone's SharedPreferences. Never
    // hardcoded, never in the repo. No key -> Wikipedia/DDG fallback.
    private fun geminiKey(): String? =
        profilePrefs.getString("gemini_api_key", null)?.trim()?.takeIf { it.length > 10 }

    private fun aiKeyHintOnce(): String {
        if (geminiKey() != null) return ""
        if (profilePrefs.getBoolean("ai_hint_shown", false)) return ""
        profilePrefs.edit().putBoolean("ai_hint_shown", true).apply()
        return "। दोस्त, app में मुफ़्त AI चाबी डाल दो तो मैं हर सवाल का जवाब खुद सोचकर दूँगी"
    }

    private fun isComplexTask(cmd: String): Boolean =
        containsAny(cmd, "pan card", "पैन कार्ड", "आवेदन", "apply", "form भर",
            "फॉर्म भर", "योजना", "सरकारी काम", "नौकरी के लिए", "job के लिए",
            "registration कर", "रजिस्ट्रेशन", "certificate बन", "प्रमाण पत्र",
            "online भर", "website पर जाकर", "वेबसाइट पर जाकर") &&
        containsAny(cmd, "करो", "कर दो", "बनाओ", "भर दो", "चाहिए", "help", "मदद")

    /** Complex task: AI breaks it into steps, speaks the plan, and asks
     *  approval before anything sensitive (submit/payment/OTP). */
    private fun planTask(cmd: String) {
        isAnswering = true; answeringSince = System.currentTimeMillis()
        Thread {
            var plan: String? = null
            try {
                plan = geminiAnswer(
                    "काम: $cmd\nइस काम को छोटे-छोटे steps में तोड़कर आसान Hindi में plan बताओ। " +
                    "बताओ कौन सी official website/app लगेगी, क्या जानकारी/दस्तावेज़ चाहिए, " +
                    "और कहाँ मेरी permission लगेगी। खुद form submit/payment/OTP का दावा मत करो।", true)
            } catch (t: Throwable) { plan = null }
            finally { isAnswering = false; answeringSince = 0L }
            if (plan != null) speak(plan +
                "। दोस्त, आगे बढ़ूँ तो बोलो, submit या payment से पहले आपकी permission लूँगी")
            else speak("दोस्त, इस बड़े काम के लिए app में मुफ़्त AI चाबी डाल दो, " +
                "फिर मैं पूरा plan बनाकर step-by-step करवाऊँगी" + aiKeyHintOnce())
        }.start()
    }

    private fun geminiAnswer(question: String, study: Boolean, english: Boolean = false): String? {
        val key = geminiKey() ?: return null
        if (!hasInternet()) return null
        val name = savedName() ?: "दोस्त"
        val system = if (english) {
            "You are Dost, $name's friendly personal AI assistant. " +
            "The user explicitly asked for English this turn only, so reply " +
            "in simple English. No markdown, bullets or emoji. " +
            (if (study) "Explain in 4-6 sentences. " else "Answer in 2-3 short sentences. ") +
            "Never say wait/one minute. If unsure, say so honestly."
        } else {
            "तुम दोस्त हो, $name की प्यारी personal AI assistant। " +
            "प्राथमिक भाषा सिर्फ़ हिंदी है। सवाल Hindi, English या Hinglish " +
            "किसी में भी हो, जवाब हमेशा आसान हिंदी (देवनागरी) में ही दो। " +
            "पूरा जवाब English में कभी मत दो; सिर्फ़ app/नाम जैसे शब्द English रह सकते हैं। " +
            "'एक मिनट रुको' या इंतज़ार वाली बात कभी मत कहो, सीधा जवाब दो। " +
            "जवाब बोलकर सुनाया जाएगा, इसलिए markdown, bullet, emoji मत लिखो। " +
            (if (study) "पढ़ाई का सवाल है, आसान भाषा में समझाकर 4-6 वाक्यों में जवाब दो। "
             else "2-3 छोटे वाक्यों में सीधा जवाब दो। ") +
            "पता न हो तो साफ़ कहो, झूठ मत बनाओ।"
        }
        val contents = JSONArray()
        synchronized(aiHistory) {
            for ((role, text) in aiHistory.takeLast(6)) {
                contents.put(JSONObject().put("role", role).put("parts",
                    JSONArray().put(JSONObject().put("text", text))))
            }
        }
        contents.put(JSONObject().put("role", "user").put("parts",
            JSONArray().put(JSONObject().put("text", question))))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", JSONObject()
                .put("temperature", 0.7).put("maxOutputTokens", 600))
        for (model in listOf("gemini-2.5-flash", "gemini-2.0-flash")) {
            val resp = httpPostJson(
                "https://generativelanguage.googleapis.com/v1beta/models/" +
                    model + ":generateContent",
                body.toString(), key) ?: continue
            try {
                val text = JSONObject(resp).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text")?.trim()
                if (!text.isNullOrBlank()) {
                    val clean = text.replace(Regex("[*#_`]"), "")
                        .replace(Regex("\\s+"), " ").trim()
                    synchronized(aiHistory) {
                        aiHistory.add("user" to question)
                        aiHistory.add("model" to clean)
                        while (aiHistory.size > 12) aiHistory.removeAt(0)
                    }
                    val capped = clean.take(900)
                    // Enforce language of this turn.
                    return if (english) {
                        if (hasDevanagari(capped))
                            translateOnline(capped.take(450), "hi", "en") ?: capped
                        else capped
                    } else ensureHindi(capped)
                }
            } catch (e: Exception) {}
        }
        return null
    }

    private fun httpPostJson(url: String, json: String, apiKey: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 8000; conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                .take(200000)
        } catch (e: Exception) { null }
        finally { try { conn?.disconnect() } catch (e: Exception) {} }
    }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 5000; conn.readTimeout = 7000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
            conn.setRequestProperty("Accept-Language", "hi-IN,hi;q=0.9,en;q=0.8")
            if (conn.responseCode !in 200..299) null
            else {
                // Cap the read so a huge page/RSS cannot hang the answer.
                val buf = ByteArray(8192); val out = java.io.ByteArrayOutputStream()
                conn.inputStream.use { input ->
                    var n = input.read(buf)
                    while (n > 0 && out.size() < 400000) {
                        out.write(buf, 0, n); n = input.read(buf)
                    }
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (t: Throwable) { null } finally { try { conn?.disconnect() } catch (e: Exception) {} }
    }

    private fun wikiAnswer(lang: String, topic: String,
                           sentences: Int = 2, maxChars: Int = 240): String? {
        if (topic.isBlank()) return null
        val search = httpGet("https://$lang.wikipedia.org/w/api.php?action=opensearch" +
            "&search=" + Uri.encode(topic) + "&limit=1&format=json") ?: return null
        val titles = JSONArray(search).optJSONArray(1) ?: return null
        if (titles.length() == 0) return null
        val title = titles.optString(0)
        if (title.isBlank()) return null
        val page = httpGet("https://$lang.wikipedia.org/w/api.php?action=query" +
            "&prop=extracts&exintro=1&explaintext=1&exsentences=$sentences&redirects=1&format=json" +
            "&titles=" + Uri.encode(title)) ?: return null
        val pages = JSONObject(page).optJSONObject("query")?.optJSONObject("pages") ?: return null
        val keys = pages.keys()
        while (keys.hasNext()) {
            val extract = pages.optJSONObject(keys.next())?.optString("extract") ?: continue
            shortAnswer(extract, maxChars, sentences)?.let { return it }
        }
        return null
    }

    private fun duckAnswer(q: String, maxChars: Int = 240): String? {
        val json = httpGet("https://api.duckduckgo.com/?q=" + Uri.encode(q) +
            "&format=json&no_html=1&skip_disambig=1") ?: return null
        val obj = JSONObject(json)
        val text = obj.optString("AbstractText").ifBlank { obj.optString("Answer") }
        return shortAnswer(text, maxChars, if (maxChars > 300) 5 else 2)
    }

    /** DuckDuckGo lite HTML results: first result snippet. */
    private fun duckLiteAnswer(q: String, maxChars: Int = 240): String? {
        val html = httpGet("https://lite.duckduckgo.com/lite/?q=" +
            Uri.encode(q) + "&kl=in-hi") ?: return null
        val snippets = Regex("result-snippet[^>]*>(.*?)</td>",
            RegexOption.DOT_MATCHES_ALL).findAll(html)
            .map { it.groupValues[1].replace(Regex("<[^>]+>"), " ")
                .replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace(Regex("\\s+"), " ").trim() }
            .filter { it.length >= 30 }.toList()
        if (snippets.isEmpty()) return null
        val joined = if (maxChars > 300) snippets.take(2).joinToString(" ")
                     else snippets[0]
        return shortAnswer(joined, maxChars, if (maxChars > 300) 5 else 2)
    }

    /** First sentences, cleaned for speech, capped for TTS. */
    private fun shortAnswer(raw: String?, maxChars: Int = 240,
                            maxSentences: Int = 2): String? {
        if (raw.isNullOrBlank()) return null
        var t = raw.replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (t.length < 15) return null
        val sentences = t.split(Regex("(?<=[।.!?])\\s+")).filter { it.isNotBlank() }
        t = sentences.take(maxSentences).joinToString(" ")
        if (t.length > maxChars)
            t = t.substring(0, maxChars).substringBeforeLast(" ") + "…"
        return t
    }

    private fun containsAny(text: String, vararg words: String) = words.any { text.contains(it) }

    private fun extractName(cmd: String, remove: List<String>): String {
        // Token/phrase aware: removing "पर" must not eat letters inside a
        // name/query word. Longest phrases first.
        var name = " " + cmd.replace(Regex("[,।!?]"), " ") + " "
        for (w in remove.sortedByDescending { it.length })
            name = name.replace(" $w ", " ")
        return name.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * v4.0 command-meaning rule: a command = verb + OBJECT. Search/play/
     * open must act on the object only, never type the whole sentence.
     * "YouTube open करके Bhojpuri song search करो" -> object "bhojpuri song".
     * Strips app names, verbs and fillers; keeps the thing named.
     */
    private fun extractObject(cmd: String, extraRemove: List<String> = emptyList()): String {
        val strip = listOf(
            "youtube open करके", "youtube खोलकर", "youtube open", "open करके",
            "खोल करके", "खोलकर", "search करो", "search कर", "search",
            "खोजो", "खोज", "ढूंढो", "ढूँढो", "ढूंढ", "dhundo", "dhoondho",
            "play करो", "play कर", "play", "प्ले करो", "प्ले",
            "youtube", "यूट्यूब", "you tube", "google", "गूगल",
            "open", "खोलो", "खोल", "kholo", "khol", "launch", "start",
            "चालू करो", "चालू", "चलाओ", "चलाव", "बजाओ", "बजाव",
            "सुनाओ", "सुनाव", "दिखाओ", "देखो", "करके", "karke",
            "कर दो", "करो", "karo", "कर", "kar", "please", "प्लीज",
            "ज़रा", "जरा", "zara", "मुझे", "mujhe", "मेरे लिए",
            "app", "ऐप", "application", "पर", "पे", "में", "par", "pe",
            "in", "on", "the", "a", "an", "to", "को", "ko")
        return extractName(cmd, strip + extraRemove)
    }

    private fun isHelpIntent(cmd: String): Boolean = containsAny(cmd,
        "क्या क्या कर सकते", "क्या-क्या कर सकते", "क्या कर सकते हो",
        "क्या कर सकती हो", "क्या कर सकता है", "क्या क्या काम",
        "क्या-क्या काम", "तुम क्या हो", "आप क्या हो", "तुम कौन हो",
        "आप कौन हो", "help", "मदद करो", "मदद चाहिए", "क्या करोगे",
        "क्या करोगी", "kya kya kar sakte", "kya kar sakte ho",
        "what can you do", "tum kya ho")

    /**
     * Search/play meaning: "X search करो" searches X (not the sentence);
     * "X play करो" plays X. YouTube named -> YouTube results directly.
     * Returns true if handled.
     */
    private fun handleSearchPlay(cmd: String): Boolean {
        val youtubeNamed = containsAny(cmd, "youtube", "यूट्यूब", "you tube")
        val searchVerb = containsAny(cmd, "search", "खोजो", "खोज", "ढूंढो",
            "ढूँढो", "ढूंढ", "dhundo", "dhoondho")
        val playVerb = containsAny(cmd, "play", "प्ले", "चलाओ", "बजाओ")
        val songWord = containsAny(cmd, "song", "गाना", "गाने", "music",
            "म्यूजिक", "संगीत", "भजन", "bhajan")
        if (youtubeNamed && (searchVerb || playVerb || songWord)) {
            val q = extractObject(cmd)
            if (q.isBlank()) openUrl("https://www.youtube.com", "YouTube खोल रही हूँ")
            else searchWeb(q, youtube = true)
            return true
        }
        if (searchVerb) {
            val q = extractObject(cmd)
            if (q.isBlank()) { speak("क्या search करूँ दोस्त, नाम बोलो"); return true }
            // A song search belongs on YouTube, not a web page of links.
            searchWeb(q, youtube = songWord)
            return true
        }
        if (playVerb && songWord) {
            playMusic(cmd); return true
        }
        return false
    }

    private fun navigate(action: String) {
        val svc = DostAccessibilityService.instance
        if (svc == null) {
            speak("Accessibility चालू नहीं है दोस्त, Settings खोल रहा हूँ, वहाँ चालू कर दो")
            try {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {}
            return
        }
        val ok = when (action) {
            "back" -> svc.goBack()
            "home" -> svc.goHome()
            else -> svc.showRecents()
        }
        if (ok) speak(when (action) {
            "back" -> "Back कर दिया"; "home" -> "Home screen पर ले आया"
            else -> "Recent apps दिखा रहा हूँ" })
        else speak("ये काम नहीं हो पाया दोस्त")
    }

    /** v5.8 on/off: EXACT tokens only. Fuzzy matching flipped
     *  antonyms ("flashlight on करो" -> बंद). Both heard = null
     *  (ambiguous -> ask, never do the opposite). Neither = toggle. */
    private fun parseOnOff(cmd: String, current: Boolean): Boolean? {
        val toks = cmd.split(" ").filter { it.isNotBlank() }
        val off = toks.any { it in setOf("बंद", "बन्द", "ऑफ", "औफ", "off",
            "band", "बुझा", "बुझाओ", "बुझा दो") } ||
            containsAny(cmd, "बंद करो", "बन्द करो", "बंद कर", "off करो")
        val on = toks.any { it in setOf("चालू", "चालु", "छालू", "ऑन", "on",
            "chalu", "जला", "जलाओ", "खोलो", "open") } ||
            containsAny(cmd, "चालू करो", "चालू कर", "on करो", "जला दो")
        return when { off && on -> null; off -> false; on -> true
            else -> !current }
    }

    private var pendingTorchAsk = false
    private fun torchCommand(cmd: String) {
        val v = parseOnOff(cmd, torchOn)
        if (v == null) {
            pendingTorchAsk = true; awaitingReply = true
            speak("flashlight चालू करूँ या बंद करूँ दोस्त?")
        } else setTorch(v)
    }

    private fun setTorch(on: Boolean) {
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { camId ->
                cm.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (id == null) { speak("इस phone में flashlight नहीं मिली"); return }
            if (!torchCallbackRegistered) {
                torchCallbackRegistered = true
                try {
                    cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                            torchOn = enabled
                        }
                    }, null)
                } catch (e: Exception) {}
            }
            try {
                cm.setTorchMode(id, on)
            } catch (e: Exception) {
                Thread.sleep(350) // camera busy: one retry
                cm.setTorchMode(id, on)
            }
            val was = torchOn; torchOn = on
            speak(when {
                on && was -> "flashlight पहले से चालू है @NAME@"
                !on && !was -> "flashlight पहले से बंद है @NAME@"
                on -> "हो गया @NAME@, flashlight चालू कर दी"
                else -> "हो गया @NAME@, flashlight बंद कर दी"
            })
        } catch (e: Exception) {
            speak(if (on) "Flashlight चालू नहीं हो पाई दोस्त" else "Flashlight बंद नहीं हो पाई दोस्त")
        }
    }

    private fun lockPhone() {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, DostDeviceAdminReceiver::class.java)
        if (dpm.isAdminActive(admin)) {
            speak("ठीक है मनीष, phone lock कर रहा हूँ")
            dpm.lockNow()
        } else {
            speak("पहले app में Device Admin permission चालू करो, तभी phone lock होगा")
        }
    }

    /** Find a saved contact whose name (fuzzy) appears in the utterance. */
    private fun spotContactName(cmd: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED) return null
        val heard = cmd.split(" ")
            .filter { !isFamousName(it) && !containsAny(it, "कौन", "क्या", "कब",
                "कहाँ", "कैसे", "क्यों", "कॉल", "call", "फोन", "phone",
                "के", "पास", "यहाँ", "यहां", "घर", "नंबर", "मोबाइल",
                "करो", "कर", "लगाओ", "लगा", "बात", "कराओ", "please") }
            .map { normalizeName(it) }.filter { it.length >= 3 }
        if (heard.isEmpty()) return null
        var best: String? = null; var bestScore = 0
        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                val seen = mutableSetOf<String>()
                while (cursor.moveToNext()) {
                    val display = cursor.getString(0) ?: continue
                    if (!seen.add(display.lowercase(Locale.ROOT))) continue
                    val ctoks = normalizeName(display).split(" ").filter { it.length >= 3 }
                    var score = 0
                    for (h in heard) for (c in ctoks) {
                        score = maxOf(score, when {
                            h == c -> 50
                            c.startsWith(h) || h.startsWith(c) -> 40
                            levenshtein(h, c) <= 1 -> 38
                            levenshtein(h, c) <= 2 && h.length >= 5 -> 28
                            else -> 0 })
                    }
                    if (score > bestScore) { bestScore = score; best = display }
                }
            }
        } catch (e: Exception) {}
        return if (bestScore >= 38) best else null
    }

    /** "सतीश वर्मा को call करो" / "सतीश वर्मा के पास call करो" / "call Satish Verma" -> name */
    private fun extractCallName(cmd: String): String {
        val fillers = listOf(
            "के पास", "के यहाँ", "के यहां", "के घर", "के नंबर पर", "के मोबाइल पर",
            "ke paas", "ke pass", "ke yahan", "ke ghar", "को", "ko", "पर", "par", "से", "se",
            "call karo", "call kar do", "call kar", "call", "कॉल करो", "कॉल कर", "कॉल",
            "phone lagao", "phone laga do", "phone karo", "phone kar", "phone",
            "फोन लगाओ", "फ़ोन लगाओ", "फोन करो", "फोन", "फ़ोन",
            "dial karo", "dial", "डायल करो", "डायल",
            "बात कराओ", "बात करा दो", "बात करा", "बात", "lagao", "लगाओ", "लगा दो", "लगा",
            "काल", "कोल", "कौल", "अनुसार", "अनुसर", "अनुसा", "अनसार", "मोबाइल", "mobile", "पास", "karo", "करो", "कर दो", "कर",
            "please", "ज़रा", "जरा", "zara", "मुझे", "mujhe", "my", "mera", "मेरा")
        var name = " $cmd "
        for (w in fillers.sortedByDescending { it.length }) name = name.replace(" $w ", " ")
        return name.replace(Regex("\\s+"), " ").trim()
    }

    private fun callContact(name: String, heard: String) {
        // v3.9: famous names / GK topics are never treated as contacts.
        // v5.6: explicit call intent still never becomes news/Q&A —
        // speak the reason instead.
        if (isFamousName(name) || isFamousName(heard)) {
            speak("दोस्त, contacts में $name नाम नहीं मिला"); return
        }
        if (name.isBlank()) {
            awaitingReply = true
            speak("किसे call करूँ दोस्त, नाम बोलो"); return
        }
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            speak("पहले app में contacts और call की permission दीजिए"); return
        }
        val matches = findContacts(name)
        when {
            matches.isEmpty() -> {
                // v5.6 misheard name ("Tikandal"): suggest similar
                // contacts and wait for choice — never fail silently,
                // never dial the guess, never go to news.
                val suggestions = findContacts(name, relaxed = true).take(4)
                if (suggestions.isNotEmpty())
                    askContactChoice("call", suggestions, null,
                        prefix = "दोस्त, $name तो नहीं मिला। ")
                else speak("दोस्त, contacts में $name नाम नहीं मिला")
            }
            // v5.6 CALL SAFETY (Manish: "बोले लगा नहीं, कहीं और लगा
            // दिया"): direct dial ONLY on exact unique match.
            // Multiple plausible matches -> ask which one (list).
            // Single fuzzy/uncertain match -> ask confirmation.
            // Never silently dial a guessed contact.
            plausibleMatches(matches).size > 1 ->
                askContactChoice("call", plausibleMatches(matches), null)
            // Always ask before dialing, even for an exact text match.
            // Speech recognition can turn "Satish Verma" into another
            // valid contact name (for example "Papa"); a high fuzzy score
            // is not proof that the spoken name was heard correctly.
            else -> askContactChoice("call", listOf(matches[0]), null)
        }
    }

    /** Matches close enough to the best that guessing could dial
     *  the wrong person. */
    private fun plausibleMatches(
        matches: List<Triple<String, String, Int>>
    ): List<Triple<String, String, Int>> {
        if (matches.isEmpty()) return emptyList()
        val top = matches[0].third
        return matches.filter { it.third >= 55 && top - it.third <= 25 }.take(4)
    }

    private fun dialContact(foundName: String, number: String) {
        speak("ठीक है @NAME@, $foundName को call कर रही हूँ")
        try {
            context.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { speak("Call लग नहीं पाई") }
    }

    // ---- v5.6 contact disambiguation / confirmation ----
    // Pending choice survives until Manish answers (हाँ / पहला /
    // दूसरा / पूरा नाम / नहीं). A new unrelated command clears it.
    private var pendingChoices: List<Triple<String, String, Int>>? = null
    private var pendingChoiceAction: String = "call" // call | sms
    private var pendingChoiceSms: String? = null
    private var pendingChoiceAt = 0L
    private var pendingChoiceReasked = false

    private fun askContactChoice(action: String,
                                 choices: List<Triple<String, String, Int>>,
                                 smsMessage: String?,
                                 prefix: String = "") {
        pendingChoices = choices
        pendingChoiceAction = action
        pendingChoiceSms = smsMessage
        pendingChoiceAt = System.currentTimeMillis()
        pendingChoiceReasked = false
        awaitingReply = true
        val verb = if (action == "sms") "message भेजूँ" else "call करूँ"
        if (choices.size == 1) {
            speak("${prefix}क्या ${choices[0].first} को $verb? हाँ या नहीं बोलो")
            return
        }
        val ordinals = listOf("पहला", "दूसरा", "तीसरा", "चौथा")
        val dupNames = choices.groupBy { it.first.lowercase(Locale.ROOT) }
            .filterValues { it.size > 1 }.keys
        val list = choices.mapIndexed { i, c ->
            val tail = if (c.first.lowercase(Locale.ROOT) in dupNames)
                ", number ${c.second.filter { it.isDigit() }.takeLast(4)}" else ""
            "${ordinals.getOrElse(i) { "${i + 1}" }} ${c.first}$tail"
        }.joinToString(", ")
        speak("${prefix}इस नाम के ${choices.size} contact मिले: $list। " +
            "किसे $verb? पहला, दूसरा बोलो या पूरा नाम बोलो")
    }

    /** Consume Manish's answer to a pending contact choice.
     *  Returns true if the utterance was the answer. */
    private fun handleContactChoice(cmd: String): Boolean {
        val choices = pendingChoices ?: return false
        fun clear() { pendingChoices = null; pendingChoiceSms = null }
        fun execute(choice: Triple<String, String, Int>) {
            val action = pendingChoiceAction; val msg = pendingChoiceSms
            clear()
            if (action == "sms" && msg != null) {
                pendingSms = choice.second to msg
                awaitingReply = true
                speak("${choice.first} को ये message भेजूँ? $msg । " +
                    "भेजने के लिए बोलो, हाँ भेजो")
            } else dialContact(choice.first, choice.second)
        }
        val replyTokens = cmd.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
        val negativeReply = replyTokens.any {
            it in setOf("नहीं", "नही", "no", "न", "cancel")
        } || containsAny(cmd, "रहने दो", "मत करो", "मत लगाओ", "नहीं करना")
        val affirmativeReply = replyTokens.any {
            it in setOf("हाँ", "हां", "हा", "जी", "yes", "yeah", "yep", "haan", "han", "ha", "ok", "okay", "ठीक")
        }
        // A clear NO must cancel before name matching; it must never become
        // a positive confirmation just because the same contact was spoken.
        if (negativeReply) {
            clear()
            speak("ठीक है दोस्त, call नहीं किया")
            return true
        }
        val ordinals = listOf(
            listOf("पहला", "पहले", "पहली", "1", "one", "first"),
            listOf("दूसरा", "दूसरे", "दूसरी", "2", "two", "second"),
            listOf("तीसरा", "तीसरे", "तीसरी", "3", "three", "third"),
            listOf("चौथा", "चौथे", "चौथी", "4", "four", "fourth"))
        val tokens = cmd.split(" ").filter { it.isNotBlank() }
        for (i in choices.indices) {
            if (tokens.any { it in ordinals[i] }) { execute(choices[i]); return true }
        }
        // v5.8 NAME FIRST: "सतीश वर्मा के पास call करो" contains करो,
        // which used to intercept before name matching -> समझ नहीं आया.
        // Full name, first name, surname only (वर्मा), or repeated
        // full call phrase all match a listed choice here.
        val stop = setOf("के", "पास", "को", "कॉल", "call", "करो", "कर",
            "लगाओ", "लगा", "phone", "फोन", "हाँ", "हां", "yes", "भेजो")
        val heardTokens = normalizeName(cmd).split(" ")
            .filter { it.length >= 3 && it !in stop }
        if (heardTokens.isNotEmpty()) {
            val scored = choices.map { ch ->
                val ct = normalizeName(ch.first).split(" ")
                    .filter { it.length >= 3 }
                var sc = 0
                for (h in heardTokens) for (t in ct) sc += when {
                    h == t -> 10
                    t.startsWith(h) || h.startsWith(t) -> 7
                    levenshtein(h, t) <= 1 -> 6
                    levenshtein(h, t) <= 2 && h.length >= 5 -> 3
                    else -> 0 }
                // surname match breaks ties between same first names
                if (ct.size >= 2 && heardTokens.any {
                        it == ct.last() || levenshtein(it, ct.last()) <= 1 })
                    sc += 8
                ch to sc
            }.filter { it.second > 0 }.sortedByDescending { it.second }
            if (scored.isNotEmpty() &&
                (scored.size == 1 || scored[0].second > scored[1].second)) {
                execute(scored[0].first); return true
            }
            if (scored.size >= 2 && scored[0].second == scored[1].second) {
                // tied (e.g. only "सतीश"): re-ask once, keep pending
                awaitingReply = true
                speak("कौन से वाले? पूरा नाम बोलो, जैसे " +
                    choices.joinToString(" या ") { it.first })
                return true
            }
        }
        // If the user clearly says a different contact + call command,
        // treat it as a NEW request, not confirmation of the previous guess.
        // This prevents "Papa ko call karo" from confirming a pending Satish call.
        if (hasExplicitCall(cmd) && heardTokens.isNotEmpty()) {
            clear()
            return false
        }
        if (affirmativeReply) {
            if (choices.size == 1) { execute(choices[0]); return true }
            awaitingReply = true
            speak("किसे? पहला, दूसरा बोलो या पूरा नाम बोलो"); return true
        }
        // v5.8: never समझ नहीं आया / drop silently while pending.
        // Within 60s, re-ask once and keep waiting; after that, drop.
        // A clearly different new command takes over at once.
        if (containsAny(cmd, "flashlight", "टॉर्च", "whatsapp", "youtube",
                "alarm", "खबर", "news", "मौसम", "गाना", "कौन है", "क्या है")) {
            clear(); return false
        }
        val age = System.currentTimeMillis() - pendingChoiceAt
        if (age < 60_000 && !pendingChoiceReasked) {
            pendingChoiceReasked = true; awaitingReply = true
            speak("समझ नहीं आया दोस्त, किसे call करूँ? " +
                choices.joinToString(", ") { it.first } +
                " — पूरा नाम या पहला, दूसरा बोलो")
            return true
        }
        // Not an answer: new command takes over, pending choice drops.
        clear()
        return false
    }

    /** Fuzzy bilingual contact search: returns (displayName, number, score) best first. */
    private fun findContacts(name: String,
                             relaxed: Boolean = false): List<Triple<String, String, Int>> {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return emptyList()
        val queryNorm = normalizeName(name)
        val queryTokens = queryNorm.split(" ").filter { it.length >= 2 }
        if (queryTokens.isEmpty()) return emptyList()
        val scored = mutableListOf<Triple<String, String, Int>>()
        val seen = mutableSetOf<String>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val display = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                // Same name with different numbers = separate choices
                // Manish must pick between; exact duplicates collapse.
                val key = display.lowercase(Locale.ROOT) + "|" +
                    number.filter { it.isDigit() }.takeLast(10)
                if (!seen.add(key)) continue
                val score = nameScore(queryNorm, queryTokens,
                    normalizeName(display), relaxed)
                if (score >= if (relaxed) 22 else 40)
                    scored.add(Triple(display, number, score))
            }
        }
        return scored.sortedByDescending { it.third }.take(5)
    }

    private fun nameScore(queryNorm: String, queryTokens: List<String>,
                          contactNorm: String, relaxed: Boolean = false): Int {
        if (contactNorm == queryNorm) return 100
        if (contactNorm.contains(queryNorm) || queryNorm.contains(contactNorm)) return 90
        val contactTokens = contactNorm.split(" ").filter { it.length >= 2 }
        var score = 0
        var maxBest = 0
        for (qt in queryTokens) {
            var best = 0
            for (ct in contactTokens) {
                best = maxOf(best, when {
                    ct == qt -> 40
                    ct.startsWith(qt) || qt.startsWith(ct) -> 32
                    qt.length >= 3 && ct.length >= 3 && ct.substring(0, 3) == qt.substring(0, 3) -> 26
                    levenshtein(qt, ct) <= 1 -> 30
                    // Relaxed = suggestion tier for misheard names
                    // ("Tikandal" -> Sikandar): only ever ASKED about,
                    // never dialled without Manish's choice.
                    levenshtein(qt, ct) <= 2 && qt.length >= 5 ->
                        if (relaxed) 30 else 22
                    else -> 0
                })
            }
            score += best
            if (best > maxBest) maxBest = best
        }
        // v3.9: at least one token must really match (exact/prefix/1-edit).
        // Loose first-3-letters matches across many garbage tokens must
        // never invent a contact (प्रधानमंत्री -> Bahadur Yadav bug).
        if (maxBest < if (relaxed) 22 else 30) return 0
        // Bonus when every query token matched something.
        if (queryTokens.all { qt -> contactTokens.any { levenshtein(qt, it) <= 2 || it.startsWith(qt) } })
            score += 10
        return minOf(score, 95)
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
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

    /**
     * Normalize a name for matching across scripts:
     * Devanagari -> roman transliteration, then spelling folding
     * (सतीश/Satish/Sateesh, वर्मा/Verma/Warma, शर्मा/Sharma all match).
     */
    private fun normalizeName(raw: String): String {
        var s = raw.lowercase(Locale.ROOT).trim()
        val dict = mapOf(
            "सतीश" to "satish", "सतीस" to "satish", "सतिश" to "satish",
            "सतीश्" to "satish", "वर्मा" to "verma", "वर्म" to "verma",
            "शर्मा" to "sharma",
            "मम्मी" to "mummy", "माँ" to "maa", "मां" to "maa", "पापा" to "papa",
            "भाई" to "bhai", "बहन" to "behen", "दोस्त" to "dost",
            "कुमार" to "kumar", "सिंह" to "singh", "यादव" to "yadav",
            "सिकंदर" to "sikandar", "सिकन्दर" to "sikandar",
            "अदव" to "yadav", "आदव" to "yadav", "जादव" to "yadav",
            "महतो" to "mahto", "देवी" to "devi", "प्रसाद" to "prasad")
        for ((k, v) in dict) s = s.replace(k, " $v ")
        s = transliterate(s)
        s = s.replace(Regex("[^a-z ]"), " ")
        // Spelling folding so Hindi/English variants collide.
        s = s.replace("ee", "i").replace("oo", "u").replace("aa", "a")
            .replace("ph", "f").replace("w", "v").replace("z", "j")
            .replace("chh", "ch").replace("kh", "k").replace("gh", "g")
            .replace("bh", "b").replace("dh", "d").replace("th", "t")
            .replace("sh", "s")
        s = Regex("(.)\\1+").replace(s, "$1") // collapse double letters
        // Surname hearing variants: Adav/Jadav = Yadav (Manish 28 Dec).
        s = s.split(" ").joinToString(" ") {
            if (it == "adav" || it == "jadav" || it == "yadab") "yadav" else it }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    /** Simple Devanagari -> roman transliteration (good enough for names). */
    private fun transliterate(s: String): String {
        val vowels = mapOf('अ' to "a", 'आ' to "aa", 'इ' to "i", 'ई' to "ee",
            'उ' to "u", 'ऊ' to "oo", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au")
        val matras = mapOf('ा' to "aa", 'ि' to "i", 'ी' to "ee", 'ु' to "u",
            'ू' to "oo", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au",
            'ं' to "n", 'ँ' to "n", 'ः' to "h")
        val cons = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "ng",
            'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "ny",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh",
            'ष' to "sh", 'स' to "s", 'ह' to "h")
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                cons.containsKey(c) -> {
                    out.append(cons[c])
                    val next = s.getOrNull(i + 1)
                    when {
                        next == '्' -> i++ // halant: no inherent vowel
                        next != null && matras.containsKey(next) -> { out.append(matras[next]); i++ }
                        else -> out.append("a")
                    }
                }
                vowels.containsKey(c) -> out.append(vowels[c])
                matras.containsKey(c) -> out.append(matras[c])
                c == '्' || c == '़' -> { }
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    private fun openApp(name: String) {
        if (name.isBlank()) { speak("कौन सा app खोलूँ, नाम बोलो"); return }
        val pm = context.packageManager
        // Known apps by exact package: WhatsApp can never become YouTube.
        val known = mapOf(
            "whatsapp" to "com.whatsapp", "व्हाट्सएप" to "com.whatsapp",
            "वाट्सएप" to "com.whatsapp", "youtube" to "com.google.android.youtube",
            "यूट्यूब" to "com.google.android.youtube",
            "facebook" to "com.facebook.katana", "फेसबुक" to "com.facebook.katana",
            "instagram" to "com.instagram.android", "इंस्टाग्राम" to "com.instagram.android",
            "telegram" to "org.telegram.messenger", "टेलीग्राम" to "org.telegram.messenger",
            "chrome" to "com.android.chrome", "क्रोम" to "com.android.chrome",
            "gmail" to "com.google.android.gm", "जीमेल" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps", "मैप" to "com.google.android.apps.maps")
        val nameLower = name.lowercase(Locale.ROOT)
        for ((k, pkg) in known) {
            if (nameLower.contains(k)) {
                val launchKnown = pm.getLaunchIntentForPackage(pkg)
                if (launchKnown == null) { speak("$name app phone में नहीं मिला दोस्त"); return }
                speak("$name खोल रही हूँ दोस्त")
                context.startActivity(launchKnown.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        val appDict = mapOf("व्हाट्सएप" to "whatsapp", "वाट्सएप" to "whatsapp",
            "व्हाट्सअप" to "whatsapp", "यूट्यूब" to "youtube",
            "फेसबुक" to "facebook", "इंस्टाग्राम" to "instagram", "कैमरा" to "camera",
            "गैलरी" to "gallery", "फोन" to "phone", "सेटिंग" to "settings")
        var query = name
        for ((k, v) in appDict) query = query.replace(k, v)
        val qNorm = normalizeName(query)
        val match = apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase(Locale.ROOT)
            label.contains(query) || normalizeName(label).contains(qNorm) ||
                qNorm.split(" ").any { t -> t.length >= 3 && normalizeName(label).contains(t) }
        }
        if (match == null) { speak("$name नाम का app नहीं मिला"); return }
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
        if (launch == null) { speak("App खुल नहीं पाया"); return }
        speak("${match.loadLabel(pm)} खोल रहा हूँ")
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun playMusic(cmd: String) {
        // Try the system "play from search" intent first, then known music apps.
        val query = extractObject(cmd).let { if (it == "song" || it == "गाना") "" else it }
        try {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                if (query.isNotBlank()) putExtra("query", query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            speak(if (query.isBlank()) "Music चला रही हूँ" else "$query चला रही हूँ")
            return
        } catch (e: Exception) { /* fall through */ }
        for (pkg in listOf("com.spotify.music", "com.google.android.apps.youtube.music", "com.jio.media.jiobeats")) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                speak("Music app खोल रहा हूँ")
                context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        speak("कोई music app नहीं मिला")
    }

    private fun help() = speak(
        "दोस्त, मैं बहुत कुछ कर सकती हूँ! Flashlight चालू-बंद, phone lock, " +
        "किसी को call लगाना, WhatsApp-YouTube जैसे app खोलना, गाना search करके चलाना, " +
        "alarm, timer और reminder लगाना, समय-तारीख और battery बताना, " +
        "volume-रौशनी बदलना, camera खोलना, SMS भेजना, notification पढ़ना, " +
        "मौसम, गिरिडीह-झारखंड-देश-दुनिया की खबरें, calculator के हिसाब, " +
        "पढ़ाई के सवालों के जवाब, alarm हटाना, note लिखना और कहानी सुनाना। " +
        "बस हे दोस्त बोलकर काम बोलो!")

    private fun joke() {
        val jokes = listOf(
            "टीचर: पप्पू, बताओ सबसे तेज़ क्या होता है? पप्पू: बिजली का bill, आता बाद में है, डर पहले लगता है!",
            "डॉक्टर: तुम्हें आराम की सख्त ज़रूरत है। मरीज़: तो फिर bill भी आराम से ही भरूँगा!",
            "एक आदमी दुकान पर गया और बोला, भाई साहब, नींद की गोली दो, लेकिन हल्की वाली, मुझे सुबह उठना भी है!")
        speak(jokes.random())
    }

    private fun battery() {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0) level * 100 / scale else -1
        val charging = (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1) ==
            BatteryManager.BATTERY_STATUS_CHARGING
        if (pct < 0) speak("Battery की जानकारी नहीं मिली")
        else speak("Battery $pct percent है" + if (charging) " और charge हो रही है" else "")
    }

    // ---------------- Alarm / timer / reminder (v4.0) ----------------
    // Manish: "पांच मिनट का alarm set करो" opened the clock at 5 and said
    // set it yourself. Meanings: "X मिनट का" = timer for X minutes;
    // "सुबह 5 बजे का" = clock alarm at 5. Both set DIRECTLY (SKIP_UI),
    // never open the clock and leave the work to him. If the clock app
    // intent fails, our own AlarmManager alarm rings instead.

    private fun isAlarmTimerIntent(cmd: String): Boolean = containsAny(cmd,
        "alarm", "अलार्म", "alaram", "timer", "टाइमर", "reminder",
        "रिमाइंडर", "याद दिला", "याद दिलाना", "जगा देना", "जगाना")

    /** Hindi/English/Hinglish number words + digits -> value, or null. */
    private fun numberWord(token: String): Int? {
        val t = token.trim()
        t.toIntOrNull()?.let { return it }
        val hindiDigits = mapOf('०' to '0', '१' to '1', '२' to '2', '३' to '3',
            '४' to '4', '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9')
        t.map { hindiDigits[it] ?: it }.joinToString("").toIntOrNull()?.let { return it }
        return mapOf(
            "एक" to 1, "दो" to 2, "तीन" to 3, "चार" to 4, "पांच" to 5,
            "पाँच" to 5, "छह" to 6, "छः" to 6, "छे" to 6, "सात" to 7,
            "आठ" to 8, "नौ" to 9, "दस" to 10, "ग्यारह" to 11, "बारह" to 12,
            "तेरह" to 13, "चौदह" to 14, "पंद्रह" to 15, "पन्द्रह" to 15,
            "सोलह" to 16, "सत्रह" to 17, "अठारह" to 18, "उन्नीस" to 19,
            "बीस" to 20, "इक्कीस" to 21, "बाईस" to 22, "तेईस" to 23,
            "चौबीस" to 24, "पच्चीस" to 25, "छब्बीस" to 26, "सत्ताईस" to 27,
            "अट्ठाईस" to 28, "उनतीस" to 29, "तीस" to 30, "चालीस" to 40,
            "पचास" to 50, "साठ" to 60,
            "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
            "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
            "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
            "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60,
            "ek" to 1, "do" to 2, "teen" to 3, "char" to 4, "paanch" to 5,
            "panch" to 5, "chhah" to 6, "saat" to 7, "aath" to 8,
            "nau" to 9, "das" to 10, "gyarah" to 11, "barah" to 12,
            "pandrah" to 15, "bees" to 20, "pachis" to 25, "tees" to 30)[t]
    }

    /** All numbers in order, digits or words ("पांच", "5", "५"). */
    private fun parseNumbers(cmd: String): List<Int> =
        cmd.replace(Regex("[,।!?]"), " ").split(" ")
            .mapNotNull { numberWord(it) }

    /** Number right before a unit word: "पांच मिनट" -> 5, "2 घंटे" -> 2. */
    private fun numberBefore(cmd: String, vararg units: String): Int? {
        val tokens = cmd.replace(Regex("[,।!?]"), " ").split(" ")
            .filter { it.isNotBlank() }
        for (i in tokens.indices) {
            if (tokens[i] in units && i > 0) numberWord(tokens[i - 1])?.let { return it }
        }
        return null
    }

    /** Duration in seconds from "X घंटे Y मिनट Z सेकंड" / "आधा घंटा". */
    private fun parseDurationSeconds(cmd: String): Int? {
        if (containsAny(cmd, "आधा घंटा", "आधे घंटे", "half hour")) return 1800
        if (containsAny(cmd, "डेढ़ घंटा", "डेढ़ घंटे")) return 5400
        val h = numberBefore(cmd, "घंटा", "घंटे", "घण्टा", "hour", "hours", "ghanta", "ghante")
        val m = numberBefore(cmd, "मिनट", "minute", "minutes", "min", "mint")
        val sec = numberBefore(cmd, "सेकंड", "सेकण्ड", "second", "seconds", "sec")
        if (h == null && m == null && sec == null) return null
        val total = (h ?: 0) * 3600 + (m ?: 0) * 60 + (sec ?: 0)
        return if (total > 0) total else null
    }

    private fun durationLabel(seconds: Int): String = when {
        seconds % 3600 == 0 -> "${seconds / 3600} घंटे"
        seconds >= 3600 -> "${seconds / 3600} घंटे ${(seconds % 3600) / 60} मिनट"
        seconds % 60 == 0 -> "${seconds / 60} मिनट"
        seconds >= 60 -> "${seconds / 60} मिनट ${seconds % 60} सेकंड"
        else -> "$seconds सेकंड"
    }

    private fun handleAlarmTimer(cmd: String) {
        val isReminder = containsAny(cmd, "reminder", "रिमाइंडर", "याद दिला")
        val duration = parseDurationSeconds(cmd)
        // "X मिनट का alarm/timer", "X मिनट बाद याद दिला" = timer/reminder.
        // A duration always wins over the word "alarm".
        if (duration != null && !containsAny(cmd, "बजे")) {
            if (isReminder) setReminder(cmd, duration)
            else setTimerSeconds(duration)
            return
        }
        // "सुबह 5 बजे", "शाम साढ़े सात बजे" = clock alarm / timed reminder.
        val clock = parseClockTime(cmd)
        if (clock != null) {
            if (isReminder) setReminderAt(cmd, clock.first, clock.second)
            else setClockAlarm(clock.first, clock.second)
            return
        }
        if (containsAny(cmd, "timer", "टाइमर")) {
            speak("कितने मिनट का timer लगाऊँ दोस्त?"); awaitingReply = true; pendingTimeKind = "timer"; return
        }
        if (isReminder) {
            speak("कितनी देर बाद याद दिलाऊँ दोस्त?"); awaitingReply = true; pendingTimeKind = "reminder"; return
        }
        speak("कितने बजे का alarm लगाऊँ दोस्त?"); awaitingReply = true; pendingTimeKind = "alarm"
    }

    /** (hour24, minute) from "5 बजे", "5:30", "साढ़े पांच", "सवा सात",
     *  "पौने छह", सुबह/दोपहर/शाम/रात. Null if no clock time named. */
    private fun parseClockTime(cmd: String): Pair<Int, Int>? {
        var hour: Int? = null
        var minute = 0
        Regex("(\\d{1,2})\\s*[:.]\\s*(\\d{2})").find(cmd)?.let {
            hour = it.groupValues[1].toInt(); minute = it.groupValues[2].toInt()
        }
        if (hour == null) {
            val tokens = cmd.replace(Regex("[,।!?]"), " ").split(" ")
                .filter { it.isNotBlank() }
            for (i in tokens.indices) {
                val n = numberWord(tokens[i]) ?: continue
                val next = tokens.getOrNull(i + 1)
                val prev = tokens.getOrNull(i - 1)
                when {
                    next == "बजे" || next == "baje" -> { hour = n }
                    prev == "साढ़े" || prev == "साढे" -> { hour = n; minute = 30 }
                    prev == "सवा" -> { hour = n; minute = 15 }
                    prev == "पौने" -> { hour = n - 1; minute = 45 }
                }
                if (hour != null) {
                    // "5 बजकर 30 मिनट" / "5 बजे 30 मिनट"
                    val after = tokens.drop(i + 1)
                    val mi = after.indexOfFirst { it == "मिनट" || it == "minute" }
                    if (mi > 0) numberWord(after[mi - 1])?.let { minute = it }
                    break
                }
            }
        }
        var h = hour ?: return null
        if (h !in 0..24) return null
        when {
            containsAny(cmd, "शाम", "रात", "दोपहर", "pm", "shaam", "raat") ->
                if (h < 12) h += 12
            containsAny(cmd, "सुबह", "subah", "am") -> if (h == 12) h = 0
        }
        return (h % 24) to (minute % 60)
    }

    private fun setTimerSeconds(seconds: Int) {
        val label = durationLabel(seconds)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, "दोस्त timer")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = try {
            if (intent.resolveActivity(context.packageManager) == null) false
            else { context.startActivity(intent); true }
        } catch (e: Exception) { false }
        if (ok) {
            val end = Calendar.getInstance().apply {
                timeInMillis = System.currentTimeMillis() + seconds * 1000L }
            recordAlarm("timer", end.get(Calendar.HOUR_OF_DAY),
                end.get(Calendar.MINUTE), end.timeInMillis, "$label timer", -1)
            speak("हो गया दोस्त, $label का timer लगा दिया")
        }
        else if (scheduleOwnAlarm(seconds * 1000L, "$label का timer पूरा हो गया दोस्त"))
            speak("हो गया दोस्त, $label का timer लगा दिया")
        else speak("Timer लग नहीं पाया दोस्त")
    }

    private fun setClockAlarm(hour: Int, minute: Int) {
        val label = clockLabel(hour, minute)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, "दोस्त alarm")
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = try {
            if (intent.resolveActivity(context.packageManager) == null) false
            else { context.startActivity(intent); true }
        } catch (e: Exception) { false }
        if (ok) {
            val next = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis())
                    add(Calendar.DAY_OF_YEAR, 1)
            }
            recordAlarm("alarm", hour, minute, next.timeInMillis,
                "$label alarm", -1)
            speak("हो गया दोस्त, $label का alarm लगा दिया"); return
        }
        // Clock app refused: our own exact alarm at that time instead.
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis())
                add(Calendar.DAY_OF_YEAR, 1)
        }
        if (scheduleOwnAlarmAt(cal.timeInMillis, "$label का alarm बज रहा है दोस्त"))
            speak("हो गया दोस्त, $label का alarm लगा दिया")
        else speak("Alarm लग नहीं पाया दोस्त")
    }

    private fun clockLabel(hour: Int, minute: Int): String {
        val period = when (hour) {
            in 4..11 -> "सुबह"; in 12..16 -> "दोपहर"
            in 17..20 -> "शाम"; else -> "रात"
        }
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        return if (minute == 0) "$period $h12 बजे"
               else "$period $h12 बजकर $minute मिनट"
    }

    /** Reminder text = object of the command, verbs/time stripped. */
    private fun reminderText(cmd: String): String {
        val cleaned = extractObject(cmd, listOf(
            "reminder", "रिमाइंडर", "याद दिला", "याद दिलाना", "याद", "दिला",
            "मिनट", "minute", "minutes", "घंटा", "घंटे", "hour", "सेकंड",
            "बाद", "बजे", "alarm", "अलार्म", "timer", "टाइमर", "लगाओ",
            "लगा", "set", "सेट", "कि", "की", "का", "के"))
        val noNums = cleaned.split(" ")
            .filter { numberWord(it) == null }.joinToString(" ").trim()
        return if (noNums.isBlank()) "याद दिला रही हूँ दोस्त" else noNums
    }

    private fun setReminder(cmd: String, seconds: Int) {
        val text = reminderText(cmd)
        if (scheduleOwnAlarm(seconds * 1000L, text))
            speak("ठीक है दोस्त, ${durationLabel(seconds)} बाद याद दिला दूँगी")
        else speak("Reminder लग नहीं पाया दोस्त")
    }

    private fun setReminderAt(cmd: String, hour: Int, minute: Int) {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis())
                add(Calendar.DAY_OF_YEAR, 1)
        }
        if (scheduleOwnAlarmAt(cal.timeInMillis, reminderText(cmd)))
            speak("ठीक है दोस्त, ${clockLabel(hour, minute)} याद दिला दूँगी")
        else speak("Reminder लग नहीं पाया दोस्त")
    }

    /** Own exact alarm (setAlarmClock: no exact-alarm permission needed,
     *  rings even if the clock app ignored us). Receiver rings + notifies. */
    private fun scheduleOwnAlarm(delayMs: Long, message: String): Boolean =
        scheduleOwnAlarmAt(System.currentTimeMillis() + delayMs, message)

    private fun scheduleOwnAlarmAt(triggerAt: Long, message: String): Boolean {
        return try {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val fire = Intent(context, DostAlarmReceiver::class.java)
                .putExtra(DostAlarmReceiver.EXTRA_MESSAGE, message)
            val pi = PendingIntent.getBroadcast(context,
                (triggerAt % Int.MAX_VALUE).toInt(), fire,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val show = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, show), pi)
            val cal = Calendar.getInstance().apply { timeInMillis = triggerAt }
            recordAlarm("own", cal.get(Calendar.HOUR_OF_DAY),
                cal.get(Calendar.MINUTE), triggerAt, message,
                (triggerAt % Int.MAX_VALUE).toInt())
            true
        } catch (e: Exception) { false }
    }


    // ---------------- v4.3: real AI-assistant brain ----------------
    // Manish: "मैं जो जो काम बता रहा हूँ वो सिर्फ ही करो — आप समझ सकते हैं
    // कि एक AI Assistant में क्या क्या चाहिए।" Full checklist, designed
    // here, not only the examples he happened to say: calculator, study
    // Q&A (class 10/11/12), alarm delete/list, unit conversion, date
    // maths, translation/dictionary/spelling, notes, story. Every item
    // COMPLETES the task and speaks the result — never opens-only.

    /** Entry point checked early in handle(). True = handled. */
    private fun handleBrain(cmd: String): Boolean {
        if (isAlarmDismissIntent(cmd)) { dismissAlarm(cmd); return true }
        if (isAlarmListIntent(cmd)) { listAlarms(); return true }
        if (tryCalculator(cmd)) return true
        if (tryUnitConversion(cmd)) return true
        if (tryDateMaths(cmd)) return true
        if (tryNotes(cmd)) return true
        if (tryDictionaryTranslate(cmd)) return true
        if (containsAny(cmd, "कहानी सुनाओ", "कहानी सुनाव", "story सुनाओ",
                "एक कहानी", "kahani sunao")) { tellStory(); return true }
        return false
    }

    // ---------- Calculator ----------
    // "दो into दो", "पच्चीस गुणा चार", "100 जमा 50", "90 भाग 3",
    // "200 का 10 प्रतिशत", "पांच का वर्ग", "144 का वर्गमूल",
    // "2 की घात 10", "पांच का पहाड़ा", "(3 जमा 4) गुणा 2" all answer aloud.

    private fun tryCalculator(cmd: String): Boolean {
        // Table (पहाड़ा)
        if (containsAny(cmd, "पहाड़ा", "पहाडा", "table सुनाओ", "table बताओ")) {
            val n = parseNumbers(cmd).firstOrNull() ?: return false
            val lines = (1..10).joinToString("। ") { "$n गुणा $it बराबर ${n * it}" }
            speak("$n का पहाड़ा सुनो दोस्त: $lines")
            return true
        }
        // Square / square root / cube
        val nums = parseNumbers(cmd)
        if (containsAny(cmd, "वर्गमूल", "square root", "sqrt") && nums.isNotEmpty()) {
            val v = kotlin.math.sqrt(nums[0].toDouble())
            speak("${nums[0]} का वर्गमूल ${fmtNum(v)} होता है दोस्त")
            return true
        }
        if (containsAny(cmd, "का वर्ग", "square", "स्क्वायर") && nums.isNotEmpty()) {
            speak("${nums[0]} का वर्ग ${nums[0] * nums[0]} होता है दोस्त")
            return true
        }
        if (containsAny(cmd, "का घन", "cube", "क्यूब") && nums.isNotEmpty()) {
            speak("${nums[0]} का घन ${nums[0] * nums[0] * nums[0]} होता है दोस्त")
            return true
        }
        // Percent of: "200 का 10 प्रतिशत" / "200 का 10 percent"
        if (containsAny(cmd, "प्रतिशत", "percent", "%") && nums.size >= 2) {
            val v = nums[0] * nums[1] / 100.0
            speak("${nums[0]} का ${nums[1]} प्रतिशत ${fmtNum(v)} होता है दोस्त")
            return true
        }
        // Power: "2 की घात 10" / "2 power 10"
        if (containsAny(cmd, "घात", "power") && nums.size >= 2) {
            val v = Math.pow(nums[0].toDouble(), nums[1].toDouble())
            speak("${nums[0]} की घात ${nums[1]} बराबर ${fmtNum(v)} होता है दोस्त")
            return true
        }
        // General expression with an operator word/symbol.
        val expr = buildExpression(cmd) ?: return false
        val value = evalExpression(expr) ?: return false
        if (value.isNaN() || value.isInfinite()) {
            speak("दोस्त, शून्य से भाग नहीं होता")
            return true
        }
        speak("बराबर ${fmtNum(value)} होता है दोस्त")
        return true
    }

    /** Words -> arithmetic expression, or null if not a calculation. */
    private fun buildExpression(cmd: String): String? {
        var c = " " + cmd + " "
        val ops = listOf(
            "divided by" to " / ", "भाग दो" to " / ", "भाग" to " / ",
            "divide" to " / ", "÷" to " / ",
            "गुणा करो" to " * ", "गुणा" to " * ", "गुणे" to " * ",
            "into" to " * ", "इंटू" to " * ", "times" to " * ", "×" to " * ",
            "जोड़ो" to " + ", "जोड़" to " + ", "जमा" to " + ",
            "plus" to " + ", "प्लस" to " + ",
            "घटाओ" to " - ", "घटा" to " - ", "minus" to " - ",
            "माइनस" to " - ",
            "प्रतिशत" to " % ", "percent" to " % ")
        var hasOp = false
        for ((w, sym) in ops) if (c.contains(w)) { c = c.replace(w, sym); hasOp = true }
        if (c.contains("*") || c.contains("+") ||
            Regex("\\d\\s*-\\s*\\d").containsMatchIn(c) ||
            Regex("\\d\\s*/\\s*\\d").containsMatchIn(c)) hasOp = true
        if (!hasOp) return null
        // Drop question/filler words, convert number words to digits.
        val filler = setOf("कितना", "कितने", "होता", "है", "होगा", "बताओ",
            "बता", "दोस्त", "calculate", "कैलकुलेटर", "calculator", "करो",
            "कर", "का", "की", "के", "को", "में", "से", "और", "what", "is",
            "बराबर", "equals", "equal", "होते", "हैं", "जवाब")
        val out = StringBuilder()
        var numbers = 0
        var pending: Double? = null // compound numbers: दो सौ = 200
        fun flush() { pending?.let { out.append(fmtNum(it)).append(' '); numbers++ }; pending = null }
        for (rawTok in c.replace(Regex("[,।!?]"), " ").split(" ")) {
            val tok = rawTok.trim()
            if (tok.isBlank() || tok in filler) continue
            when {
                tok in listOf("+", "-", "*", "/", "%", "(", ")") -> {
                    flush(); out.append(tok).append(' ')
                }
                tok == "सौ" || tok == "sau" -> pending = (pending ?: 1.0) * 100
                tok == "हज़ार" || tok == "हजार" || tok == "hazaar" || tok == "hazar" ->
                    pending = (pending ?: 1.0) * 1000
                tok == "लाख" || tok == "lakh" -> pending = (pending ?: 1.0) * 100000
                tok == "करोड़" || tok == "crore" -> pending = (pending ?: 1.0) * 10000000
                tok == "आधा" || tok == "aadha" -> pending = (pending ?: 0.0) + 0.5
                tok == "दशमलव" || tok == "point" -> { flush(); out.append(". ") }
                else -> {
                    val n = numberWord(tok) ?: tok.toDoubleOrNull()
                    if (n != null) {
                        // "दो सौ पचास": add smaller part after multiplier.
                        pending = if (pending != null && pending!! >= 100)
                            pending!! + n.toDouble() else (pending ?: 0.0) + n.toDouble()
                    } else if (tok.all { it.isDigit() || it == '.' }) {
                        flush(); out.append(tok).append(' '); numbers++
                    } else if (tok.length > 1 && tok.any { it.isDigit() }) {
                        // glued like "2x3" or "5+5"
                        flush(); out.append(tok.replace("x", "*")).append(' '); numbers++
                    }
                    // unknown words ignored (mishears/filler)
                }
            }
        }
        flush()
        val expr = out.toString().trim()
        if (numbers < 2) return null
        if (!expr.any { it in "+-*/%" }) return null
        return expr
    }

    /** Recursive-descent evaluator: + - * / % ( ) unary minus. */
    private fun evalExpression(expr: String): Double? {
        val toks = Regex("\\d+\\.?\\d*|\\.\\d+|[+\\-*/%()]")
            .findAll(expr).map { it.value }.toList()
        if (toks.isEmpty()) return null
        return evalTokens(toks)
    }

    private fun evalTokens(toks: List<String>): Double? {
        class Parser {
            var pos = 0
            fun peek(): String? = toks.getOrNull(pos)
            fun expr(): Double? {
                var v = term() ?: return null
                while (peek() == "+" || peek() == "-") {
                    val op = toks[pos++]; val r = term() ?: return null
                    v = if (op == "+") v + r else v - r
                }
                return v
            }
            fun term(): Double? {
                var v = factor() ?: return null
                while (peek() == "*" || peek() == "/") {
                    val op = toks[pos++]; val r = factor() ?: return null
                    v = if (op == "*") v * r else v / r
                }
                return v
            }
            fun factor(): Double? {
                var v: Double
                when {
                    peek() == "-" -> { pos++; v = -(factor() ?: return null) }
                    peek() == "(" -> {
                        pos++; v = expr() ?: return null
                        if (peek() == ")") pos++ else return null
                    }
                    else -> {
                        v = peek()?.toDoubleOrNull() ?: return null
                        pos++
                    }
                }
                if (peek() == "%") { pos++; v /= 100.0 }
                return v
            }
        }
        val parser = Parser()
        val result = parser.expr() ?: return null
        return if (parser.pos == toks.size) result else null
    }

    private fun fmtNum(v: Double): String = when {
        v.isNaN() || v.isInfinite() -> v.toString()
        v == kotlin.math.floor(v) && kotlin.math.abs(v) < 1e15 ->
            v.toLong().toString()
        else -> String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    }

    // ---------- Unit conversion ----------
    private fun tryUnitConversion(cmd: String): Boolean {
        // Temperature first (not a simple factor).
        val nums = parseNumbers(cmd)
        if (containsAny(cmd, "सेल्सियस", "celsius") &&
            containsAny(cmd, "फारेनहाइट", "fahrenheit") && nums.isNotEmpty()) {
            val f = nums[0] * 9.0 / 5.0 + 32
            speak("${nums[0]} डिग्री सेल्सियस बराबर ${fmtNum(f)} डिग्री फारेनहाइट होता है दोस्त")
            return true
        }
        if (containsAny(cmd, "फारेनहाइट", "fahrenheit") &&
            containsAny(cmd, "सेल्सियस", "celsius") && nums.isNotEmpty()) {
            val cels = (nums[0] - 32) * 5.0 / 9.0
            speak("${nums[0]} डिग्री फारेनहाइट बराबर ${fmtNum(cels)} डिग्री सेल्सियस होता है दोस्त")
            return true
        }
        // unit name -> (factor to base, display, group)
        val units = listOf(
            Triple(listOf("मिलीमीटर", "millimeter", "mm"), 0.001 to "मिलीमीटर", "len"),
            Triple(listOf("सेंटीमीटर", "centimeter", "cm"), 0.01 to "सेंटीमीटर", "len"),
            Triple(listOf("इंच", "inch"), 0.0254 to "इंच", "len"),
            Triple(listOf("फुट", "फीट", "foot", "feet", "ft"), 0.3048 to "फुट", "len"),
            Triple(listOf("गज", "yard"), 0.9144 to "गज", "len"),
            Triple(listOf("किलोमीटर", "kilometer", "km"), 1000.0 to "किलोमीटर", "len"),
            Triple(listOf("मील", "mile"), 1609.34 to "मील", "len"),
            Triple(listOf("मीटर", "meter", "metre"), 1.0 to "मीटर", "len"),
            Triple(listOf("मिलीग्राम", "milligram", "mg"), 0.001 to "मिलीग्राम", "wt"),
            Triple(listOf("किलोग्राम", "kilogram", "किलो", "kg"), 1000.0 to "किलोग्राम", "wt"),
            Triple(listOf("क्विंटल", "quintal"), 100000.0 to "क्विंटल", "wt"),
            Triple(listOf("टन", "tonne", "ton"), 1000000.0 to "टन", "wt"),
            Triple(listOf("ग्राम", "gram"), 1.0 to "ग्राम", "wt"),
            Triple(listOf("मिलीलीटर", "milliliter", "ml"), 1.0 to "मिलीलीटर", "vol"),
            Triple(listOf("लीटर", "liter", "litre"), 1000.0 to "लीटर", "vol"),
            Triple(listOf("सेकंड", "second"), 1.0 to "सेकंड", "time"),
            Triple(listOf("मिनट", "minute"), 60.0 to "मिनट", "time"),
            Triple(listOf("घंटा", "घंटे", "hour"), 3600.0 to "घंटा", "time"),
            Triple(listOf("दिन", "day"), 86400.0 to "दिन", "time"),
            Triple(listOf("सप्ताह", "हफ्ता", "week"), 604800.0 to "सप्ताह", "time"),
            Triple(listOf("साल", "वर्ष", "year"), 31557600.0 to "साल", "time"))
        // Find units in order of appearance in the sentence.
        val found = mutableListOf<Pair<Int, Triple<List<String>, Pair<Double, String>, String>>>()
        for (u in units) for (name in u.first) {
            val idx = cmd.indexOf(name)
            if (idx >= 0) { found.add(idx to u); break }
        }
        val ordered = found.sortedBy { it.first }.map { it.second }
            .distinctBy { it.second.second }
        if (ordered.size < 2 || nums.isEmpty()) return false
        val from = ordered[0]; val to = ordered[1]
        if (from.third != to.third) return false
        if (!containsAny(cmd, "कितने", "कितना", "बदलो", "बदल", "में", "बराबर",
                "convert", "होते", "होता", "होंगे")) return false
        val value = nums[0] * from.second.first / to.second.first
        speak("${nums[0]} ${from.second.second} बराबर ${fmtNum(value)} ${to.second.second} होता है दोस्त")
        return true
    }

    // ---------- Date maths ----------
    private fun tryDateMaths(cmd: String): Boolean {
        val fmt = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale("hi", "IN"))
        val nums = parseNumbers(cmd)
        when {
            containsAny(cmd, "परसों") && containsAny(cmd, "दिन", "तारीख") -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 2) }
                speak("परसों ${fmt.format(cal.time)} होगा दोस्त"); return true
            }
            containsAny(cmd, "कल") && containsAny(cmd, "कौन सा दिन", "कौनसा दिन", "तारीख") -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
                speak("कल ${fmt.format(cal.time)} होगा दोस्त"); return true
            }
            nums.isNotEmpty() && containsAny(cmd, "दिन बाद") -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, nums[0]) }
                speak("${nums[0]} दिन बाद ${fmt.format(cal.time)} होगा दोस्त"); return true
            }
            nums.isNotEmpty() && containsAny(cmd, "दिन पहले") -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -nums[0]) }
                speak("${nums[0]} दिन पहले ${fmt.format(cal.time)} था दोस्त"); return true
            }
            containsAny(cmd, "उम्र", "आयु", "age") && nums.isNotEmpty() &&
                nums[0] in 1900..2100 -> {
                val age = Calendar.getInstance().get(Calendar.YEAR) - nums[0]
                speak("अगर जन्म ${nums[0]} में हुआ है तो उम्र करीब $age साल होगी दोस्त")
                return true
            }
        }
        return false
    }

    // ---------- Notes (save / list / delete, spoken) ----------
    private val notesPrefs by lazy {
        context.getSharedPreferences("dost_notes", Context.MODE_PRIVATE) }

    private fun tryNotes(cmd: String): Boolean {
        if (containsAny(cmd, "नोटिफिकेशन", "notification")) return false
        if (!containsAny(cmd, "note", "नोट", "लिख लो", "लिखलो", "याद रखो",
                "मेरे notes", "मेरे नोट")) return false
        val notes = notesPrefs.getStringSet("notes", emptySet())?.toMutableSet()
            ?: mutableSetOf()
        when {
            containsAny(cmd, "सुनाओ", "बताओ", "पढ़ो", "दिखाओ", "list") -> {
                if (notes.isEmpty()) speak("दोस्त, अभी कोई note save नहीं है")
                else speak("आपके notes सुनो दोस्त: " +
                    notes.mapIndexed { i, n -> "${i + 1}. $n" }.joinToString("। "))
            }
            containsAny(cmd, "हटाओ", "हटा", "मिटाओ", "delete", "साफ़ करो", "साफ करो") -> {
                notes.clear()
                notesPrefs.edit().putStringSet("notes", notes).apply()
                speak("हो गया दोस्त, सारे notes हटा दिए")
            }
            else -> {
                val text = extractName(cmd, listOf("note कर लो", "note करो",
                    "note", "नोट कर लो", "नोट करो", "नोट", "लिख लो", "लिखलो",
                    "याद रखो", "कर लो", "करो", "कि"))
                if (text.isBlank()) {
                    speak("क्या note करूँ दोस्त, बोलो")
                } else {
                    notes.add(text)
                    notesPrefs.edit().putStringSet("notes", notes).apply()
                    speak("हो गया दोस्त, note कर लिया: $text")
                }
            }
        }
        return true
    }

    // ---------- Dictionary / translation / spelling (spoken) ----------
    private fun tryDictionaryTranslate(cmd: String): Boolean {
        // Spelling: "school की spelling बताओ"
        if (containsAny(cmd, "spelling", "स्पेलिंग", "वर्तनी")) {
            val word = extractName(cmd, listOf("की spelling", "spelling",
                "स्पेलिंग", "वर्तनी", "बताओ", "क्या है", "की", "का"))
                .split(" ").firstOrNull { it.isNotBlank() } ?: return false
            speak("$word की spelling है दोस्त: " +
                word.uppercase(Locale.ROOT).toCharArray().joinToString("-"))
            return true
        }
        // Meaning: "honest का मतलब क्या है" / "किताब का meaning"
        if (containsAny(cmd, "का मतलब", "मतलब क्या", "meaning", "अर्थ क्या",
                "का अर्थ")) {
            val word = extractName(cmd, listOf("का मतलब क्या है", "का मतलब",
                "मतलब क्या है", "मतलब", "meaning", "अर्थ क्या है", "का अर्थ",
                "क्या है", "बताओ", "होता है"))
                .split(" ").firstOrNull { it.isNotBlank() } ?: return false
            speakMeaning(word)
            return true
        }
        // Translation spoken: "hello को हिंदी में क्या कहते हैं",
        // "धन्यवाद को english में"
        if (containsAny(cmd, "हिंदी में", "english में", "अंग्रेजी में",
                "अंग्रेज़ी में", "translate", "अनुवाद")) {
            val toHindi = containsAny(cmd, "हिंदी में")
            val phrase = extractName(cmd, listOf("को हिंदी में क्या कहते हैं",
                "हिंदी में क्या कहते हैं", "हिंदी में", "को english में",
                "english में", "अंग्रेजी में", "अंग्रेज़ी में", "translate करो",
                "translate", "अनुवाद करो", "अनुवाद", "क्या कहते हैं",
                "कैसे कहते हैं", "बताओ", "को"))
            if (phrase.isBlank()) return false
            speakTranslation(phrase, toHindi)
            return true
        }
        return false
    }

    private fun speakMeaning(word: String) {
        isAnswering = true; answeringSince = System.currentTimeMillis()
        Thread {
            var answer: String? = null
            try {
                val isEnglish = word.all { it.code < 128 }
                if (isEnglish) {
                    val json = httpGet("https://api.dictionaryapi.dev/api/v2/entries/en/" +
                        Uri.encode(word))
                    if (json != null) {
                        val def = JSONArray(json).optJSONObject(0)
                            ?.optJSONArray("meanings")?.optJSONObject(0)
                            ?.optJSONArray("definitions")?.optJSONObject(0)
                            ?.optString("definition")
                        val hindi = translateOnline(word, "en", "hi")
                        if (!def.isNullOrBlank())
                            answer = "$word का मतलब है" +
                                (if (hindi != null) " $hindi।" else "।") + " $def"
                    }
                    if (answer == null) {
                        val hindi = translateOnline(word, "en", "hi")
                        if (hindi != null) answer = "$word का मतलब $hindi होता है दोस्त"
                    }
                } else {
                    val english = translateOnline(word, "hi", "en")
                    if (english != null)
                        answer = "$word को english में $english कहते हैं दोस्त"
                }
            } catch (t: Throwable) { answer = null }
            finally { isAnswering = false; answeringSince = 0L }
            speak(answer ?: "दोस्त, $word का मतलब अभी नहीं मिला, फिर पूछो")
        }.start()
    }

    private fun speakTranslation(phrase: String, toHindi: Boolean) {
        isAnswering = true; answeringSince = System.currentTimeMillis()
        Thread {
            val result = try {
                translateOnline(phrase, if (toHindi) "en" else "hi",
                    if (toHindi) "hi" else "en")
            } catch (t: Throwable) { null }
            finally { isAnswering = false; answeringSince = 0L }
            if (result != null)
                speak(if (toHindi) "$phrase को हिंदी में $result कहते हैं दोस्त"
                      else "$phrase को english में $result कहते हैं दोस्त")
            else speak("दोस्त, अनुवाद अभी नहीं हो पाया, internet check करो")
        }.start()
    }

    /** Free MyMemory translation API, no key. */
    private fun translateOnline(text: String, from: String, to: String): String? {
        val json = httpGet("https://api.mymemory.translated.net/get?q=" +
            Uri.encode(text) + "&langpair=$from|$to") ?: return null
        val translated = JSONObject(json).optJSONObject("responseData")
            ?.optString("translatedText")?.trim()
        return if (translated.isNullOrBlank() ||
            translated.equals(text, ignoreCase = true)) null else translated
    }

    private fun tellStory() {
        val stories = listOf(
            "एक गाँव में एक चालाक लोमड़ी रहती थी। एक दिन उसे पेड़ पर बैठा कौआ दिखा, " +
                "जिसकी चोंच में रोटी का टुकड़ा था। लोमड़ी बोली, कौआ भाई, तुम्हारी आवाज़ " +
                "बहुत मीठी है, एक गाना सुनाओ। कौए ने गाना गाने के लिए चोंच खोली और " +
                "रोटी नीचे गिर गई। लोमड़ी रोटी लेकर भाग गई। सीख यह है दोस्त, " +
                "झूठी तारीफ़ में कभी नहीं आना चाहिए।",
            "एक प्यासा कौआ पानी की तलाश में उड़ रहा था। उसे एक घड़ा मिला, लेकिन पानी " +
                "बहुत नीचे था। कौए ने एक-एक करके कंकड़ घड़े में डाले, पानी ऊपर आ गया " +
                "और उसने पानी पी लिया। सीख यह है दोस्त, मेहनत और समझदारी से हर " +
                "मुश्किल काम हो जाता है।",
            "एक खरगोश और कछुए में दौड़ हुई। खरगोश तेज़ भागा और रास्ते में सो गया। " +
                "कछुआ धीरे-धीरे चलता रहा और जीत गया। सीख यह है दोस्त, धीरे-धीरे " +
                "लगातार मेहनत करने वाला ही सफल होता है।")
        speak(stories.random())
    }

    // ---------- Alarm delete / list ----------
    // "सुबह पांच बजे का alarm हटा दो" must actually remove it: clock-app
    // dismiss intent (search by time) + cancel our own AlarmManager
    // alarms recorded when set. List speaks what is set.

    private fun isAlarmDismissIntent(cmd: String): Boolean =
        containsAny(cmd, "alarm", "अलार्म", "timer", "टाइमर", "reminder",
            "रिमाइंडर") &&
        containsAny(cmd, "हटाओ", "हटा दो", "हटा", "बंद करो", "बंद कर दो",
            "रद्द", "मिटाओ", "delete", "cancel", "कैंसिल", "बन्द करो")

    private fun isAlarmListIntent(cmd: String): Boolean =
        containsAny(cmd, "alarm", "अलार्म", "timer", "टाइमर") &&
        containsAny(cmd, "कौन से", "कौनसा", "कौन सा", "list", "लिस्ट",
            "कितने alarm", "लगे हैं", "लगा है", "दिखाओ")

    private val alarmPrefs by lazy {
        context.getSharedPreferences("dost_alarms", Context.MODE_PRIVATE) }

    /** Record every alarm/timer/reminder we set, so delete/list work. */
    private fun recordAlarm(kind: String, hour: Int, minute: Int,
                            triggerAt: Long, message: String, requestCode: Int) {
        val entries = alarmPrefs.getStringSet("alarms", emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        entries.removeAll { it.split("|").getOrNull(3)?.toLongOrNull()
            ?.let { t -> t < System.currentTimeMillis() - 60000 } == true }
        entries.add("$kind|$hour|$minute|$triggerAt|$message|$requestCode")
        alarmPrefs.edit().putStringSet("alarms", entries).apply()
    }

    private fun storedAlarms(): MutableSet<String> {
        val entries = alarmPrefs.getStringSet("alarms", emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        entries.removeAll { it.split("|").getOrNull(3)?.toLongOrNull()
            ?.let { t -> t < System.currentTimeMillis() - 60000 } == true }
        return entries
    }

    private fun cancelOwnAlarm(entry: String) {
        val parts = entry.split("|")
        val code = parts.getOrNull(5)?.toIntOrNull() ?: return
        try {
            val fire = Intent(context, DostAlarmReceiver::class.java)
                .putExtra(DostAlarmReceiver.EXTRA_MESSAGE, parts.getOrNull(4) ?: "")
            val pi = PendingIntent.getBroadcast(context, code, fire,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            if (pi != null) {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pi); pi.cancel()
            }
        } catch (e: Exception) {}
    }

    private fun dismissAlarm(cmd: String) {
        val entries = storedAlarms()
        val all = containsAny(cmd, "सारे", "सभी", "all", "पूरे")
        val clock = parseClockTime(cmd)
        var removedOwn = 0
        val remaining = mutableSetOf<String>()
        for (entry in entries) {
            val parts = entry.split("|")
            val h = parts.getOrNull(1)?.toIntOrNull()
            val m = parts.getOrNull(2)?.toIntOrNull()
            val match = all || (clock != null && h == clock.first && m == clock.second) ||
                (clock == null && containsAny(cmd, "timer", "टाइमर") &&
                    parts.getOrNull(0) == "timer") ||
                (clock == null && !all && entries.size == 1)
            if (match) { cancelOwnAlarm(entry); removedOwn++ }
            else remaining.add(entry)
        }
        alarmPrefs.edit().putStringSet("alarms", remaining).apply()
        // Clock-app alarm: dismiss by time search, no UI.
        var clockDismissed = false
        if (clock != null && !containsAny(cmd, "timer", "टाइमर")) {
            val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM).apply {
                putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE,
                    "android.intent.extra.alarm.SEARCH_MODE_TIME")
                putExtra(AlarmClock.EXTRA_HOUR, clock.first)
                putExtra(AlarmClock.EXTRA_MINUTES, clock.second)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            clockDismissed = try {
                if (intent.resolveActivity(context.packageManager) == null) false
                else { context.startActivity(intent); true }
            } catch (e: Exception) { false }
        }
        val label = if (clock != null) clockLabel(clock.first, clock.second) + " का "
                    else ""
        speak(when {
            all -> "हो गया दोस्त, सारे alarm हटा दिए"
            removedOwn > 0 || clockDismissed ->
                "हो गया दोस्त, ${label}alarm हटा दिया"
            clock != null ->
                "दोस्त, ${label}alarm नहीं मिला, शायद पहले से हटा है"
            else -> "दोस्त, हटाने के लिए कोई alarm नहीं मिला"
        })
    }

    private fun listAlarms() {
        val entries = storedAlarms()
        alarmPrefs.edit().putStringSet("alarms", entries).apply()
        if (entries.isEmpty()) {
            speak("दोस्त, अभी कोई alarm नहीं लगा है। लगाना हो तो बोलो, " +
                "सुबह पांच बजे का alarm लगाओ")
            // Also show the clock app's alarms screen so he can see any
            // alarm set outside दोस्त.
            try {
                context.startActivity(Intent(AlarmClock.ACTION_SHOW_ALARMS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {}
            return
        }
        val labels = entries.sortedBy {
            it.split("|").getOrNull(3)?.toLongOrNull() ?: Long.MAX_VALUE
        }.map { entry ->
            val p = entry.split("|")
            val h = p.getOrNull(1)?.toIntOrNull() ?: 0
            val m = p.getOrNull(2)?.toIntOrNull() ?: 0
            when (p.getOrNull(0)) {
                "timer" -> "timer, ${clockLabel(h, m)} बजेगा"
                "reminder" -> "reminder, ${clockLabel(h, m)}"
                else -> "${clockLabel(h, m)} का alarm"
            }
        }
        speak("दोस्त, ये alarm लगे हैं: " +
            labels.mapIndexed { i, l -> "${i + 1}. $l" }.joinToString("। "))
    }


    private fun volume(cmd: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when {
            containsAny(cmd, "mute", "बंद", "चुप", "silent") -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                speak("आवाज़ बंद कर दी")
            }
            containsAny(cmd, "कम", "down", "धीरे", "घटा") -> {
                repeat(3) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI) }
                speak("आवाज़ कम कर दी")
            }
            else -> {
                repeat(3) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }
                speak("आवाज़ बढ़ा दी")
            }
        }
    }

    private fun brightness(cmd: String) {
        if (!Settings.System.canWrite(context)) {
            speak("Brightness बदलने के लिए settings में दोस्त को permission दो")
            try {
                context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { }
            return
        }
        val current = try {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (e: Exception) { 128 }
        val delta = if (containsAny(cmd, "कम", "down", "घटा")) -60 else 60
        val next = (current + delta).coerceIn(10, 255)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, next)
        speak(if (delta > 0) "रोशनी बढ़ा दी" else "रोशनी कम कर दी")
    }

    private fun openSettings(action: String, message: String) {
        try {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            speak(message)
        } catch (e: Exception) { speak("Settings खुल नहीं पाई") }
    }

    private fun openUrl(url: String, message: String) {
        speak(message)
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { speak("ये खुल नहीं पाया दोस्त") }
    }

    private fun searchWeb(query: String, youtube: Boolean) {
        if (query.isBlank()) { speak("क्या search करूँ, बोलो"); return }
        speak("$query search कर रहा हूँ")
        try {
            val uri = if (youtube)
                Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
            else
                Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Intent.ACTION_WEB_SEARCH)
                    .putExtra(SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e2: Exception) { speak("Search खुल नहीं पाया") }
        }
    }

    private var pendingSms: Pair<String, String>? = null

    private fun sendSms(cmd: String) {
        // Confirmation flow: "हाँ भेजो" confirms a pending SMS.
        if (containsAny(cmd, "हाँ भेज", "हां भेज", "yes send") && pendingSms != null) {
            val (number, message) = pendingSms!!; pendingSms = null
            doSendSms(number, message); return
        }
        // Meaning: verb भेजो, object = message, person = name before को.
        // "सतीश को message भेजो कि कल आऊंगा" / "सतीश को sms करो कल आऊंगा"
        // "message भेजो सतीश को कल आऊंगा" — message must not contain the
        // command words themselves.
        var body = extractName(cmd, listOf("sms भेजो", "message भेजो",
            "मैसेज भेजो", "संदेश भेजो", "sms करो", "message करो",
            "sms", "message", "मैसेज", "संदेश", "भेजो", "भेज", "bhejo"))
        val koIdx = body.indexOf(" को ")
        if (koIdx < 0) {
            speak("समझ नहीं आया दोस्त, फिर से बोलो"); return
        }
        val before = body.substring(0, koIdx).trim()
        val after = body.substring(koIdx + 4).trim()
            .removePrefix("कि ").trim()
        // Name is normally before को; if words before को look like the
        // message start, first token(s) after को are the name instead.
        val name: String; val message: String
        if (before.isNotBlank() && before.split(" ").size <= 3) {
            name = before; message = after
        } else {
            val toks = after.split(" ")
            if (toks.size < 2) { speak("समझ नहीं आया दोस्त, फिर से बोलो"); return }
            name = toks.first(); message = toks.drop(1).joinToString(" ")
        }
        if (name.isBlank() || message.isBlank()) {
            speak("समझ नहीं आया दोस्त, फिर से बोलो"); return
        }
        // v5.6: same contact safety as call — multiple/fuzzy matches
        // ask first, never message a guessed person.
        val matches = findContacts(name)
        when {
            matches.isEmpty() -> {
                val suggestions = findContacts(name, relaxed = true).take(4)
                if (suggestions.isNotEmpty())
                    askContactChoice("sms", suggestions, message,
                        prefix = "दोस्त, $name तो नहीं मिला। ")
                else speak("$name नाम का contact नहीं मिला")
            }
            plausibleMatches(matches).size > 1 ->
                askContactChoice("sms", plausibleMatches(matches), message)
            matches[0].third >= 90 -> {
                pendingSms = matches[0].second to message
                awaitingReply = true
                speak("${matches[0].first} को ये message भेजूँ? $message । " +
                    "भेजने के लिए बोलो, हाँ भेजो")
            }
            else -> askContactChoice("sms", listOf(matches[0]), message)
        }
    }

    private fun doSendSms(number: String, message: String) {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            speak("पहले SMS की permission दो"); return
        }
        try {
            @Suppress("DEPRECATION")
            val sms = if (android.os.Build.VERSION.SDK_INT >= 31)
                context.getSystemService(SmsManager::class.java)
            else SmsManager.getDefault()
            sms.sendTextMessage(number, null, message, null, null)
            speak("Message भेज दिया")
        } catch (e: Exception) { speak("Message भेज नहीं पाया") }
    }

    private fun findContactNumber(name: String): String? =
        findContacts(name).firstOrNull()?.second


    companion object {
        /** Last spoken reply, shown in the app so Manish can verify
         *  TTS/speaker separately from the mic. */
        @Volatile var lastReplyText: String = ""
    }
}
