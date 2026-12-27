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

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val hindi = Locale("hi", "IN")
                val result = tts?.setLanguage(hindi)
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    val enIn = tts?.setLanguage(Locale("en", "IN"))
                    if (enIn == TextToSpeech.LANG_MISSING_DATA || enIn == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.language = Locale.ENGLISH
                    }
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
                    val best = voices.maxWithOrNull(compareBy(
                        { femaleScore(it.name) },
                        { it.quality },
                        { if (it.isNetworkConnectionRequired) 1 else 0 }))
                    if (best != null) tts?.voice = best
                } catch (e: Exception) {}
                tts?.setPitch(1.15f)
                tts?.setSpeechRate(1.04f)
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
                // TTS failed: never leave the recognizer paused forever.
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

    fun speak(rawText: String) {
        // Address: saved profile name, else दोस्त. NEVER @NAME@ (Manish
        // removed it, 27 Dec 2026: "@NAME@ बोलना नहीं है, दोस्त सिर्फ").
        val text = rawText.replace("@NAME@", savedName() ?: "दोस्त")
        val now = System.currentTimeMillis()
        synchronized(recentlySpoken) {
            recentlySpoken.add(now to text)
            recentlySpoken.removeAll { now - it.first > 20000 }
        }
        if (!isSpeaking) {
            isSpeaking = true
            requestAudioFocus()
            // Hard-pause the recognizer BEFORE audio starts (synchronous).
            try { onSpeechStart?.invoke() } catch (e: Exception) {}
        }
        if (!ttsReady) { pendingSpeech.add(text); return }
        enqueueSpeech(text)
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
            "^(hey|hello|हेलो|हैलो|हे|हेड|ए|ओ)?\\s*(दोस्तों|दोस्त|dosto|dost)\\s*[,।]?\\s*")
        while (true) {
            val next = wakeRe.replaceFirst(cmd, "").trim()
            if (next == cmd || next.isBlank()) break
            cmd = next
        }
        for (w in listOf("hey dost", "hello dost", "हे दोस्त", "हेलो दोस्त"))
            cmd = cmd.replace(w, " ")
        cmd = cmd.replace(Regex("\\s+"), " ").trim()
        cmd = normalizeLocal(cmd)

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
        if (isAlarmTimerIntent(cmd)) { handleAlarmTimer(cmd); return true }
        if (handleSearchPlay(cmd)) return true
        // v3.9 HARD RULE (Manish phone test): a question is NEVER a call.
        // "भारत का प्रधानमंत्री कौन है" was turning into "Bahadur Yadav को
        // call करूँ?" because कौन misheard as कॉल/काल triggered fuzzy call
        // intent and loose contact matching invented a person. Questions
        // route to Q&A/news BEFORE any contact matching, always.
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
                setTorch(parseOnOff(cmd, torchOn)); true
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
            containsAny(cmd, "क्रिकेट", "cricket", "खेल", "sports", "मैच", "match", "score", "स्कोर") -> {
                speakNews("क्रिकेट खेल खबर"); true
            }
            containsAny(cmd, "शेयर", "sensex", "nifty", "सेंसेक्स", "निफ्टी",
                "सोना", "चांदी", "पेट्रोल", "डीज़ल", "बाज़ार भाव", "बाजार भाव") -> {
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
                if (q.isBlank()) speak("क्या translate करूँ, बोलो")
                else openUrl("https://translate.google.com/?sl=auto&tl=en&text=" + Uri.encode(q),
                    "$q का अनुवाद खोल रहा हूँ"); true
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
            setTorch(parseOnOff(cmd, torchOn)); return true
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
        speak("हाँ @NAME@, $place का मौसम देखती हूँ")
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
                            (if (rain != null) " बारिश का chance $rain percent है।" else "")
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
        speak("हाँ @NAME@, एक मिनट, $label की खबरें लाती हूँ!")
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

    private fun answerQuestion(cmd: String) {
        val q = cmd.trim()
        if (q.length < 3) { speak("समझ नहीं आया दोस्त, फिर से बोलो"); return }
        offlineAnswer(q)?.let { speak(it); return }
        isAnswering = true; answeringSince = System.currentTimeMillis()
        speak("हाँ @NAME@, एक मिनट, अभी बताती हूँ!")
        Thread {
            var answer: String? = null
            try {
                // Many fallbacks + retry: answer MUST come (Manish:
                // "बताना ही होगा, ये नहीं कि नहीं बता पाऊंगा").
                val topic = cleanQuestion(q)
                answer = wikiAnswer("hi", topic)
                    ?: wikiAnswer("hi", q)
                    ?: duckAnswer(q)
                    ?: wikiAnswer("en", topic)
                    ?: googleSnippet(q)
                    ?: wikiAnswer("hi", topic) // one retry (net hiccup)
            } catch (t: Throwable) { answer = null }
            finally { isAnswering = false; answeringSince = 0L }
            // ALWAYS speak something — never silence.
            speak(answer ?: if (hasInternet())
                "दोस्त, इसका जवाब अभी नहीं मिला, दूसरे शब्दों में पूछो"
                else "दोस्त, phone में internet नहीं चल रहा, इसलिए जवाब नहीं ला पाई")
        }.start()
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
            "when is", "where is", "tell me", "के बारे में")
        for (w in drop) t = t.replace(" $w ", " ")
        return t.replace(Regex("\\s+"), " ").trim().ifBlank { q }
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

    private fun wikiAnswer(lang: String, topic: String): String? {
        if (topic.isBlank()) return null
        val search = httpGet("https://$lang.wikipedia.org/w/api.php?action=opensearch" +
            "&search=" + Uri.encode(topic) + "&limit=1&format=json") ?: return null
        val titles = JSONArray(search).optJSONArray(1) ?: return null
        if (titles.length() == 0) return null
        val title = titles.optString(0)
        if (title.isBlank()) return null
        val page = httpGet("https://$lang.wikipedia.org/w/api.php?action=query" +
            "&prop=extracts&exintro=1&explaintext=1&exsentences=2&redirects=1&format=json" +
            "&titles=" + Uri.encode(title)) ?: return null
        val pages = JSONObject(page).optJSONObject("query")?.optJSONObject("pages") ?: return null
        val keys = pages.keys()
        while (keys.hasNext()) {
            val extract = pages.optJSONObject(keys.next())?.optString("extract") ?: continue
            shortAnswer(extract)?.let { return it }
        }
        return null
    }

    private fun duckAnswer(q: String): String? {
        val json = httpGet("https://api.duckduckgo.com/?q=" + Uri.encode(q) +
            "&format=json&no_html=1&skip_disambig=1") ?: return null
        val obj = JSONObject(json)
        val text = obj.optString("AbstractText").ifBlank { obj.optString("Answer") }
        return shortAnswer(text)
    }

    /** First 1-2 sentences, cleaned for speech, max ~240 chars. */
    private fun shortAnswer(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var t = raw.replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (t.length < 15) return null
        val sentences = t.split(Regex("(?<=[।.!?])\\s+")).filter { it.isNotBlank() }
        t = sentences.take(2).joinToString(" ")
        if (t.length > 240) t = t.substring(0, 240).substringBeforeLast(" ") + "…"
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

    /** On/off from misheard words: बंद/बन्द/ऑफ/बुझा vs चालू/ऑन/जला.
     *  Neither heard -> toggle current state. */
    private fun parseOnOff(cmd: String, current: Boolean): Boolean {
        val off = fuzzyHas(cmd, "बंद", "बन्द", "ऑफ", "औफ", "off", "band", "बुझा", "बुझाओ", "बन")
        val on = fuzzyHas(cmd, "चालू", "चालु", "ऑन", "on", "chalu", "जला", "जलाओ", "खोलो")
        return when { off && !on -> false; on && !off -> true; else -> !current }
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
                "कहाँ", "कैसे", "क्यों", "कॉल", "call", "फोन", "phone") }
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
            "के पास", "ke paas", "ke pass", "को", "ko", "पर", "par", "से", "se",
            "call karo", "call kar do", "call kar", "call", "कॉल करो", "कॉल कर", "कॉल",
            "phone lagao", "phone laga do", "phone karo", "phone kar", "phone",
            "फोन लगाओ", "फ़ोन लगाओ", "फोन करो", "फोन", "फ़ोन",
            "dial karo", "dial", "डायल करो", "डायल",
            "बात कराओ", "बात करा दो", "बात करा", "बात", "lagao", "लगाओ", "लगा दो", "लगा",
            "काल", "कोल", "कौल", "मोबाइल", "mobile", "पास", "karo", "करो", "कर दो", "कर",
            "please", "ज़रा", "जरा", "zara", "मुझे", "mujhe", "my", "mera", "मेरा")
        var name = " $cmd "
        for (w in fillers.sortedByDescending { it.length }) name = name.replace(" $w ", " ")
        return name.replace(Regex("\\s+"), " ").trim()
    }

    private fun callContact(name: String, heard: String) {
        // v3.9: famous names / GK topics are never treated as contacts.
        if (isFamousName(name) || isFamousName(heard)) {
            answerQuestion(heard); return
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
            matches.isEmpty() ->
                speak("दोस्त, contacts में $name नाम नहीं मिला")
            matches.size > 1 && matches[0].third - matches[1].third < 15 -> {
                // Question flow: wait for Manish's answer AFTER speech+cooldown,
                // never treat दोस्त's own question as the answer (v3.2).
                awaitingReply = true
                speak("${matches[0].first} और ${matches[1].first}, किसे call करूँ?")
            }
            else -> {
                val (foundName, number, _) = matches[0]
                speak("ठीक है @NAME@, $foundName को call कर रही हूँ")
                try {
                    context.startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) { speak("Call लग नहीं पाई") }
            }
        }
    }

    /** Fuzzy bilingual contact search: returns (displayName, number, score) best first. */
    private fun findContacts(name: String): List<Triple<String, String, Int>> {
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
                if (!seen.add(display.lowercase(Locale.ROOT))) continue
                val score = nameScore(queryNorm, queryTokens, normalizeName(display))
                if (score >= 40) scored.add(Triple(display, number, score))
            }
        }
        return scored.sortedByDescending { it.third }.take(3)
    }

    private fun nameScore(queryNorm: String, queryTokens: List<String>, contactNorm: String): Int {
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
                    levenshtein(qt, ct) <= 2 && qt.length >= 5 -> 22
                    else -> 0
                })
            }
            score += best
            if (best > maxBest) maxBest = best
        }
        // v3.9: at least one token must really match (exact/prefix/1-edit).
        // Loose first-3-letters matches across many garbage tokens must
        // never invent a contact (प्रधानमंत्री -> Bahadur Yadav bug).
        if (maxBest < 30) return 0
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
            "सतीश" to "satish", "वर्मा" to "verma", "शर्मा" to "sharma",
            "मम्मी" to "mummy", "माँ" to "maa", "मां" to "maa", "पापा" to "papa",
            "भाई" to "bhai", "बहन" to "behen", "दोस्त" to "dost",
            "कुमार" to "kumar", "सिंह" to "singh", "यादव" to "yadav",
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
        "मौसम, गिरिडीह-झारखंड-देश-दुनिया की खबरें और कोई भी सवाल पूछो तो जवाब देना। " +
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
        if (ok) speak("हो गया दोस्त, $label का timer लगा दिया")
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
        if (ok) { speak("हो गया दोस्त, $label का alarm लगा दिया"); return }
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
            true
        } catch (e: Exception) { false }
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
        val number = findContactNumber(name)
        if (number == null) { speak("$name नाम का contact नहीं मिला"); return }
        pendingSms = number to message
        awaitingReply = true
        speak("$name को ये message भेजूँ? $message । भेजने के लिए बोलो, Hey दोस्त हाँ भेजो")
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

}
