# 🎙️ दोस्त Assistant — मनीष का Personal Assistant App

"Hey दोस्त" बोलो, और phone तुम्हारा काम करेगा — बिल्कुल Google Assistant की तरह, Hindi में।

## 📥 APK कैसे download करें

1. इस GitHub repo में ऊपर **Actions** tab खोलो।
2. सबसे ऊपर वाली **Build Android APK** run पर click करो (हरी ✓ वाली)।
3. नीचे **Artifacts** में `dost-assistant-debug-apk` मिलेगा — उसे download करो।
4. Zip खोलकर अंदर की `app-debug.apk` file phone में install करो।
   - Install करते समय phone पूछे तो "इस source से install करने दो" (Allow) कर देना।

## ⚙️ पहली बार setup (permissions)

App खोलकर बटन दबाते जाओ:

1. **Mic, Contacts, Call, SMS permission दो** — आवाज़ सुनने, नाम से phone लगाने और SMS के लिए।
2. **Device Admin चालू करो** — "phone lock करो" command के लिए ज़रूरी है।
3. **Battery restriction हटाओ** — ताकि app background में सुनता रहे।
4. **Notification access** (चाहो तो) — "notification पढ़ो" के लिए: Phone Settings → Apps → Special access → Notification access → दोस्त Assistant चालू करो।
5. फिर **▶ सुनना शुरू करो** दबाओ। ऊपर notification दिखेगा "दोस्त सुन रहा है"।

## 🗣️ क्या-क्या बोल सकते हो

हर command से पहले **"Hey दोस्त"** बोलो:

| काम | ऐसे बोलो |
|---|---|
| Flashlight | Hey दोस्त, flashlight on करो / बंद करो |
| Phone lock | Hey दोस्त, मेरा phone lock करो |
| Call | Hey दोस्त, मम्मी को phone लगाओ |
| App खोलना | Hey दोस्त, WhatsApp खोलो / YouTube खोलो / Settings खोलो |
| Music | Hey दोस्त, music चलाओ |
| Alarm | Hey दोस्त, सुबह 5 बजे alarm लगाओ |
| Timer/Reminder | Hey दोस्त, 10 मिनट का timer लगाओ |
| समय | Hey दोस्त, कितने बजे हैं |
| तारीख | Hey दोस्त, आज कौन सा दिन है |
| Battery | Hey दोस्त, battery कितनी है |
| Volume | Hey दोस्त, आवाज़ बढ़ाओ / कम करो / बंद करो |
| Brightness | Hey दोस्त, रोशनी बढ़ाओ / कम करो |
| Camera | Hey दोस्त, camera खोलो |
| Google search | Hey दोस्त, झारखंड news search करो |
| YouTube search | Hey दोस्त, YouTube पर भोजपुरी गाना search करो |
| SMS | Hey दोस्त, मम्मी को SMS भेजो मैं घर आ रहा हूँ → फिर "Hey दोस्त, हाँ भेजो" |
| Notification | Hey दोस्त, notification पढ़ो |
| Wi-Fi / Bluetooth | Hey दोस्त, Wi-Fi खोलो / Bluetooth खोलो |
| चुटकुला | Hey दोस्त, चुटकुला सुनाओ |
| पहचान | Hey दोस्त, तुम कौन हो / मेरा नाम क्या है |
| मदद | Hey दोस्त, मदद करो (सारे काम गिनाएगा) |

## ⚠️ सच बात — limits

- ये app Android के SpeechRecognizer से सुनता है, Google Assistant जैसा हमेशा-जागता wake-word engine नहीं है।
- **Screen बंद/lock होने पर हर phone पर नहीं सुन पाएगा** — कुछ phones battery बचाने के लिए background सुनना रोक देते हैं। Screen चालू हो तब सबसे अच्छा काम करता है।
- Hindi पहचान के लिए अक्सर internet चाहिए।
- कभी-कभी सुनने की "beep" आवाज़ आ सकती है।
- Wi-Fi/Bluetooth सीधे on/off Android नहीं करने देता, इसलिए उनकी settings खुल जाती हैं।
- Brightness के लिए पहली बार settings में permission देनी होगी।

## 🛠️ Developers के लिए

- Kotlin, कोई external library नहीं, कोई API key नहीं — सारे commands fixed हैं।
- Build: GitHub Actions (`.github/workflows/android.yml`) हर push पर debug APK बनाकर artifact में डालता है।
- Local build: JDK 17 + Android SDK के साथ `gradle :app:assembleDebug`

## v3.0 (27 Dec 2026)
- Hands-free wake word: continuous offline Vosk Hindi recognition
  (vosk-model-small-hi-0.22 downloaded in CI, bundled in APK ~55 MB).
  One steady mic stream — no on/off cycling. Say "Hey दोस्त" + command.
- One task at a time: busy state ignores new wake words until the task
  finishes or the failure reason is spoken; no next-task prompts.
- Every failure speaks the reason in friendly Hindi.
- Back/Home/Recents via Accessibility service (enable once in Settings).
- Hindi/English/Hinglish command parsing, fuzzy bilingual contact matching.
- Fixed debug keystore (base64 in repo) so updates install over old app.
  Note: v3 signature differs from v2, so one last uninstall of v2 is needed.
