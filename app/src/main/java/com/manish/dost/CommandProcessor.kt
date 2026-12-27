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
import android.provider.Settings
import android.telephony.SmsManager
import java.util.Locale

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
    private var utteranceCounter = 0
    private val activeUtterances = mutableSetOf<String>()
    private val recentlySpoken = mutableListOf<Pair<Long, String>>()
    private var audioFocusRequest: AudioFocusRequest? = null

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

    fun speak(text: String) {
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
        for (w in listOf("hey dost", "hello dost", "हे दोस्त", "हेलो दोस्त", "दोस्तो", "दोस्त", "dosto", "dost"))
            cmd = cmd.replace(w, " ")
        cmd = cmd.replace(Regex("\\s+"), " ").trim()

        if (pendingSms != null && containsAny(cmd, "हाँ भेज", "हां भेज", "yes")) {
            sendSms(cmd); return true
        }
        return when {
            containsAny(cmd, "back करो", "back kar", "बैक करो", "बैक कर", "पीछे जाओ",
                "पीछे करो", "वापस जाओ", "go back") -> { navigate("back"); true }
            containsAny(cmd, "home जाओ", "home screen", "होम जाओ", "होम स्क्रीन",
                "go home", "घर जाओ") -> { navigate("home"); true }
            containsAny(cmd, "recent", "रीसेंट", "हाल के app", "हाल के ऐप") -> {
                navigate("recents"); true
            }
            containsAny(cmd, "flashlight", "torch", "टॉर्च", "फ्लैशलाइट", "फ्लैश", "flash", "बत्ती", "लाइट", "light on", "light off", "light band", "light chalu") -> {
                val on = !containsAny(cmd, "off", "band", "बंद", "बुझा", "bujh")
                setTorch(on); true
            }
            containsAny(cmd, "lock", "लॉक", "बंद करो phone", "phone बंद", "फ़ोन बंद", "फोन बंद", "phone band karo", "mobile lock") -> {
                lockPhone(); true
            }
            containsAny(cmd, "music", "गाना", "म्यूजिक", "संगीत", "song", "gana", "gaana", "प्ले करो") &&
                !containsAny(cmd, "youtube", "यूट्यूब") -> {
                playMusic(cmd); true
            }
            containsAny(cmd, "call", "कॉल", "phone लगाओ", "फोन लगाओ", "फ़ोन लगाओ",
                "phone karo", "फोन करो", "dial", "डायल", "phone lagao", "call karo",
                "call kar", "बात कराओ", "बात करा") -> {
                callContact(extractCallName(cmd), raw.trim()); true
            }
            containsAny(cmd, "खोलो", "open", "kholo", "चालू करो", "khol", "start karo", "launch") -> {
                val name = extractName(cmd, listOf("खोलो", "open", "kholo", "khol", "चालू करो", "start karo", "launch", "app", "ऐप", "करो", "karo", "please"))
                openApp(name); true
            }
                        containsAny(cmd, "कैसे हो", "क्या हाल", "kaise ho", "kya haal", "how are you") -> {
                speak("मैं एकदम बढ़िया हूँ मनीष, तुम्हारा दोस्त जो हूँ। तुम बताओ, क्या हाल है, कोई काम है तो बोलो"); true
            }
            containsAny(cmd, "धन्यवाद", "thank", "शुक्रिया", "shukriya") -> {
                speak("अरे इसमें धन्यवाद कैसा मनीष, दोस्त के काम आना ही तो मेरा काम है"); true
            }
            containsAny(cmd, "bye", "अलविदा", "फिर मिलेंगे", "बाय") -> {
                speak("ठीक है मनीष, फिर मिलेंगे। जब काम हो, Hey दोस्त बोल देना, मैं यहीं हूँ"); true
            }
            containsAny(cmd, "शुभ प्रभात", "good morning", "सुप्रभात") -> {
                speak("शुभ प्रभात मनीष! दिन अच्छा जाए तुम्हारा। बताओ, आज क्या काम है"); true
            }
            containsAny(cmd, "शुभ रात्रि", "good night", "सो जाओ") -> {
                speak("शुभ रात्रि मनीष, आराम से सोओ। मैं जागकर सुनता रहूँगा, काम हो तो Hey दोस्त बोल देना"); true
            }
            containsAny(cmd, "help", "मदद", "क्या कर सकते", "क्या-क्या") -> { help(); true }
            containsAny(cmd, "तुम कौन", "तुम्हारा नाम", "your name") -> {
                speak("मैं तुम्हारा दोस्त हूँ मनीष, तुम्हारा अपना personal assistant"); true
            }
            containsAny(cmd, "मेरा नाम") -> { speak("आपका नाम मनीष कुमार वर्मा है"); true }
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
            containsAny(cmd, "alarm", "अलार्म", "alaram") -> { setAlarm(cmd); true }
            containsAny(cmd, "timer", "टाइमर", "reminder", "रिमाइंडर", "याद दिला") -> { setTimer(cmd); true }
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
                if (latest.isNullOrBlank()) speak("कोई notification नहीं है, या notification access चालू नहीं है। Settings में जाकर दोस्त को notification access दो")
                else speak("आखिरी notification: $latest")
                true
            }
            containsAny(cmd, "sms", "message भेज", "मैसेज भेज", "संदेश भेज") -> { sendSms(cmd); true }
            containsAny(cmd, "मौसम", "weather", "बारिश होगी", "तापमान", "mausam", "barish", "temperature") -> {
                var place = extractName(cmd, listOf("मौसम", "weather", "mausam", "का", "ka", "कैसा है", "kaisa hai",
                    "बताओ", "batao", "बारिश होगी", "barish", "तापमान", "temperature", "in", "में", "आज", "aaj"))
                if (place.isBlank() || containsAny(place, "गिरिडीह", "giridih")) place = "Giridih Jharkhand"
                openUrl("https://www.google.com/search?q=" + Uri.encode("$place weather"),
                    "$place का मौसम खोल रहा हूँ"); true
            }
            containsAny(cmd, "खबर", "समाचार", "news", "न्यूज़", "न्यूज", "khabar", "samachar") -> {
                when {
                    containsAny(cmd, "मेरा channel", "मेरा चैनल", "अपना झारखंड") ->
                        openUrl("https://www.youtube.com/@ApnaJharkhandNewsOfficial",
                            "आपका अपना झारखंड न्यूज़ channel खोल रहा हूँ")
                    containsAny(cmd, "गिरिडीह", "giridih") ->
                        openUrl("https://www.google.com/search?q=" + Uri.encode("Giridih Jharkhand latest news Hindi"),
                            "गिरिडीह की ताज़ा खबरें खोल रहा हूँ")
                    containsAny(cmd, "झारखंड", "jharkhand") ->
                        openUrl("https://www.google.com/search?q=" + Uri.encode("Jharkhand latest news Hindi"),
                            "झारखंड की ताज़ा खबरें खोल रहा हूँ")
                    else -> openUrl("https://news.google.com/topstories?hl=hi&gl=IN",
                        "आज की बड़ी खबरें खोल रहा हूँ")
                }; true
            }
            containsAny(cmd, "map", "मैप", "रास्ता", "directions", "कैसे जाऊँ", "कैसे जाऊं", "कहाँ है", "कहां है") -> {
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
                val q = extractName(cmd, listOf("youtube पर", "youtube में", "youtube", "यूट्यूब पर",
                    "यूट्यूब", "search करो", "search", "ढूंढो", "ढूँढो", "चलाओ", "देखो", "खोलो", "play करो", "play", "प्ले करो", "प्ले", "पे", "पर", "में"))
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
                val q = extractName(cmd, listOf("youtube पर", "youtube में", "youtube", "search करो", "search", "ढूंढो", "ढूँढो", "देखो"))
                searchWeb(q, youtube = true); true
            }
            containsAny(cmd, "search", "google पर", "ढूंढ", "ढूँढ", "dhundo", "google par", "google karo") -> {
                val q = extractName(cmd, listOf("search करो", "search", "google पर", "google", "ढूंढो", "ढूँढो"))
                searchWeb(q, youtube = false); true
            }
            else -> false
        }
    }

    private fun containsAny(text: String, vararg words: String) = words.any { text.contains(it) }

    private fun extractName(cmd: String, remove: List<String>): String {
        var name = cmd
        for (w in remove) name = name.replace(w, " ")
        return name.replace(Regex("\\s+"), " ").trim()
    }

    private fun navigate(action: String) {
        val svc = DostAccessibilityService.instance
        if (svc == null) {
            speak("Back और home के लिए Accessibility permission चालू नहीं है, " +
                "इसलिए ये काम नहीं हो पाया। Settings खोल रहा हूँ, वहाँ दोस्त Assistant को चालू कर दीजिए")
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
        else speak("ये काम नहीं हो पाया, phone ने back/home action स्वीकार नहीं किया")
    }

    private fun setTorch(on: Boolean) {
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { camId ->
                cm.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (id == null) { speak("इस phone में flashlight नहीं मिली"); return }
            cm.setTorchMode(id, on)
            speak(if (on) "हो गया दोस्त, flashlight चालू कर दी" else "हो गया दोस्त, flashlight बंद कर दी")
        } catch (e: Exception) {
            speak("Flashlight चालू नहीं हो पाई")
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

    /** "सतीश वर्मा को call करो" / "सतीश वर्मा के पास call करो" / "call Satish Verma" -> name */
    private fun extractCallName(cmd: String): String {
        val fillers = listOf(
            "के पास", "ke paas", "ke pass", "को", "ko", "पर", "par", "से", "se",
            "call karo", "call kar do", "call kar", "call", "कॉल करो", "कॉल कर", "कॉल",
            "phone lagao", "phone laga do", "phone karo", "phone kar", "phone",
            "फोन लगाओ", "फ़ोन लगाओ", "फोन करो", "फोन", "फ़ोन",
            "dial karo", "dial", "डायल करो", "डायल",
            "बात कराओ", "बात करा दो", "बात करा", "lagao", "लगाओ", "karo", "करो",
            "please", "ज़रा", "जरा", "zara", "मुझे", "mujhe", "my", "mera", "मेरा")
        var name = " $cmd "
        for (w in fillers.sortedByDescending { it.length }) name = name.replace(" $w ", " ")
        return name.replace(Regex("\\s+"), " ").trim()
    }

    private fun callContact(name: String, heard: String) {
        if (name.isBlank()) {
            awaitingReply = true
            speak("किसे call करूँ, नाम बोलिए। जैसे, सतीश वर्मा को call करो"); return
        }
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            speak("पहले app में contacts और call की permission दीजिए"); return
        }
        val matches = findContacts(name)
        when {
            matches.isEmpty() ->
                speak("मनीष, मैंने सुना, $heard । लेकिन contacts में $name नाम नहीं मिला, इसलिए call नहीं कर पाया। " +
                    "नाम contacts में जैसा save है, वैसा बोलकर फिर कोशिश कीजिए")
            matches.size > 1 && matches[0].third - matches[1].third < 15 -> {
                // Question flow: wait for Manish's answer AFTER speech+cooldown,
                // never treat दोस्त's own question as the answer (v3.2).
                awaitingReply = true
                speak("contacts में ${matches[0].first} और ${matches[1].first} दोनों मिले। " +
                    "किसे call करूँ, पूरा नाम बोलिए")
            }
            else -> {
                val (foundName, number, _) = matches[0]
                speak("ठीक है मनीष, $foundName को call कर रहा हूँ")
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
                if (score >= 45) scored.add(Triple(display, number, score))
            }
        }
        return scored.sortedByDescending { it.third }.take(3)
    }

    private fun nameScore(queryNorm: String, queryTokens: List<String>, contactNorm: String): Int {
        if (contactNorm == queryNorm) return 100
        if (contactNorm.contains(queryNorm) || queryNorm.contains(contactNorm)) return 90
        val contactTokens = contactNorm.split(" ").filter { it.length >= 2 }
        var score = 0
        for (qt in queryTokens) {
            var best = 0
            for (ct in contactTokens) {
                best = maxOf(best, when {
                    ct == qt -> 40
                    ct.startsWith(qt) || qt.startsWith(ct) -> 32
                    levenshtein(qt, ct) <= 1 -> 30
                    levenshtein(qt, ct) <= 2 && qt.length >= 5 -> 22
                    else -> 0
                })
            }
            score += best
        }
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
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0)
        val appDict = mapOf("व्हाट्सएप" to "whatsapp", "यूट्यूब" to "youtube",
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
        val query = extractName(cmd, listOf("music", "गाना", "म्यूजिक", "संगीत", "song", "चलाओ", "बजाओ", "play"))
        try {
            val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                if (query.isNotBlank()) putExtra("query", query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            speak("Music चला रहा हूँ")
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
        "मैं ये कर सकता हूँ: flashlight on-off, phone lock, किसी को phone लगाना, app खोलना, " +
        "music चलाना, alarm और timer लगाना, समय और तारीख बताना, battery बताना, " +
        "volume और brightness बदलना, camera खोलना, Google और YouTube पर search, " +
        "SMS भेजना, notification पढ़ना, मौसम और खबरें खोलना, map पर रास्ता, translate, " +
        "YouTube और website खोलना और चुटकुला सुनाना। बस बोलिए")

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

    private fun parseNumbers(cmd: String): List<Int> {
        val hindiDigits = mapOf('०' to '0','१' to '1','२' to '2','३' to '3','४' to '4',
            '५' to '5','६' to '6','७' to '7','८' to '8','९' to '9')
        val normalized = cmd.map { hindiDigits[it] ?: it }.joinToString("")
        return Regex("\\d+").findAll(normalized).map { it.value.toInt() }.toList()
    }

    private fun setAlarm(cmd: String) {
        val nums = parseNumbers(cmd)
        if (nums.isEmpty()) { speak("कितने बजे का alarm लगाऊँ, समय बोलो, जैसे सुबह पाँच बजे"); return }
        var hour = nums[0]; val minute = if (nums.size > 1) nums[1] else 0
        if (containsAny(cmd, "शाम", "रात", "दोपहर", "pm") && hour < 12) hour += 12
        if (containsAny(cmd, "सुबह", "am") && hour == 12) hour = 0
        try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour % 24)
                putExtra(AlarmClock.EXTRA_MINUTES, minute % 60)
                putExtra(AlarmClock.EXTRA_MESSAGE, "दोस्त alarm")
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            speak("${hour % 24} बजकर ${minute % 60} मिनट का alarm लगा रहा हूँ")
        } catch (e: Exception) { speak("Alarm लग नहीं पाया") }
    }

    private fun setTimer(cmd: String) {
        val nums = parseNumbers(cmd)
        if (nums.isEmpty()) { speak("कितने मिनट का timer लगाऊँ, बोलो"); return }
        var seconds = nums[0] * 60
        if (containsAny(cmd, "second", "सेकंड")) seconds = nums[0]
        if (containsAny(cmd, "घंटा", "hour")) seconds = nums[0] * 3600
        try {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                putExtra(AlarmClock.EXTRA_MESSAGE, "दोस्त timer")
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            speak("Timer लगा रहा हूँ")
        } catch (e: Exception) { speak("Timer लग नहीं पाया") }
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
        } catch (e: Exception) { speak("Internet या browser नहीं मिला, online काम नहीं हो पाया") }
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
        // Expected: "<name> को sms भेजो <message>" — best-effort parsing.
        val cleaned = extractName(cmd, listOf("sms भेजो", "sms", "message भेजो", "मैसेज भेजो", "संदेश भेजो"))
        val parts = cleaned.split(" को ", limit = 2)
        if (parts.size < 2 || parts[1].isBlank()) {
            speak("ऐसे बोलो: मम्मी को SMS भेजो, मैं घर आ रहा हूँ"); return
        }
        val name = parts[0].trim(); val message = parts[1].trim()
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
