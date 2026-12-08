package pk.hisab.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * The whole voice conversation: greet, daily update, then listen -> think -> speak, until he says goodbye.
 * Tapping anywhere on the screen stops the voice and starts listening.
 */
class MainActivity : Activity() {

    private lateinit var store: Store
    private lateinit var status: TextView
    private val ui = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private var tone: ToneGenerator? = null

    private var started = false
    private var ttsReady = false
    private var speaking = false
    private var listening = false
    private var busy = false
    private var ending = false
    private var keepAlive = false
    private var askedMic = false
    private var silentCount = 0
    private var netErrors = 0
    private var afterSpeak: (() -> Unit)? = null

    private val convo = JSONArray()
    private var pending: JSONObject? = null
    private var secondAsked = false

    // speech recognition: which service, what went wrong, and the Google pop-up fallback
    private lateinit var debug: TextView
    private var recService = "none"
    private var allServices = ""
    private var lastError = 0
    private var errorStreak = 0
    private var popupMode = false
    private var spokeThisTurn = false
    private var notUnderstood = 0
    private var noMatchTotal = 0
    private var cloudEar: CloudEar? = null
    private var cloudMode = false
    private var cloudNote = ""
    // typing: family can also write entries and questions
    private lateinit var typeBox: EditText
    private lateinit var confirmRow: LinearLayout
    private var lastInputTyped = false
    private val watchdog = Runnable { onListenTimeout() }

    // ---------------- lifecycle ----------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        buildUi()
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 40) } catch (e: Exception) { null }
    }

    override fun onResume() {
        super.onResume()
        val backFromSetup = keepAlive
        keepAlive = false
        if (Prefs.apiKey(this).isBlank()) {
            keepAlive = true
            startActivity(Intent(this, SetupActivity::class.java))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!askedMic) {
                askedMic = true
                keepAlive = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            } else {
                status.text = "حساب کو مائیک کی اجازت چاہیے۔ فون کی ترتیبات میں اجازت دیں۔"
            }
            return
        }
        if (!started) {
            started = true
            initVoice()
        } else if (backFromSetup && ttsReady && !speaking && !busy) {
            speak("جی، آپ کو کیا چاہیے؟") { listen() }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        keepAlive = false
    }

    override fun onStop() {
        super.onStop()
        // setup screen, permission question or Google's listening pop-up is on top: keep going
        if (keepAlive || isChangingConfigurations) return
        tts?.stop()
        speaking = false
        afterSpeak = null
        stopListening()
        // every "Hey Google, open Hisab" starts fresh with the greeting
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SPEECH) return
        keepAlive = false
        if (!listening) return
        listening = false
        ui.removeCallbacks(watchdog)
        val list: List<String> = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) ?: emptyList()
        if (resultCode == RESULT_OK && list.isNotEmpty() && list[0].isNotBlank()) heard(list) else onNothingHeard()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { recognizer?.destroy() } catch (e: Exception) { }
        tts?.shutdown()
        tone?.release()
    }

    // ---------------- screen ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.parseColor("#0F2A1C"))
            setPadding(dp(24), dp(48), dp(24), dp(24))
            contentDescription = "حساب۔ بولنے کے لیے سکرین کو چھوئیں۔"
        }
        val title = TextView(this).apply {
            text = "حساب"
            textSize = 44f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F2C46D"))
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            text = "..."
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(24))
        }
        val settings = Button(this).apply {
            text = "ترتیبات (دبا کر رکھیں)"
            textSize = 13f
            alpha = 0.5f
            setOnLongClickListener {
                keepAlive = true
                startActivity(Intent(this@MainActivity, SetupActivity::class.java))
                true
            }
        }
        // small technical line for the family when testing; Ashfaq never needs it
        debug = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#7FA08C"))
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
        }
        root.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(debug, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // yes / no buttons, shown only while a change is waiting for confirmation
        confirmRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        for ((label, reply) in listOf("ہاں ✓" to "ہاں", "نہیں ✗" to "نہیں")) {
            confirmRow.addView(Button(this).apply {
                text = label
                textSize = 20f
                setOnClickListener { sendTyped(reply) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(confirmRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // write instead of speaking
        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        typeBox = EditText(this).apply {
            hint = "یہاں لکھیں، مثلاً: احمد کے پاس دو بکریاں چالیس ہزار میں لیں"
            textSize = 16f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#7FA08C"))
            maxLines = 3
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) { // typing: stop the voice and the microphone
                    lastInputTyped = true
                    afterSpeak = null
                    if (speaking) { speaking = false; tts?.stop() }
                    stopListening()
                    status.text = "لکھ کر بھیجیں"
                }
            }
        }
        val send = Button(this).apply {
            text = "بھیجیں"
            textSize = 16f
            setOnClickListener { sendTyped(typeBox.text.toString()) }
        }
        typeRow.addView(typeBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        typeRow.addView(send, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(typeRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        root.addView(settings, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.setOnClickListener { onScreenTap() }
        status.setOnClickListener { onScreenTap() }
        setContentView(root)
    }

    private fun onScreenTap() {
        if (!started || !ttsReady || ending) return
        lastInputTyped = false
        if (speaking) {
            speaking = false
            afterSpeak = null
            tts?.stop()
            if (!busy) listen()
        } else if (!listening && !busy) {
            silentCount = 0
            netErrors = 0
            listen()
        }
    }

    // ---------------- voice out ----------------

    private fun initVoice() {
        status.text = "تیار ہو رہا ہوں..."
        // Prefer Google's recogniser: the phone maker's one (e.g. Xiaomi's) may not know Urdu
        val comp = pickRecognizer()
        try {
            recognizer = when {
                comp != null -> SpeechRecognizer.createSpeechRecognizer(this, comp)
                SpeechRecognizer.isRecognitionAvailable(this) -> SpeechRecognizer.createSpeechRecognizer(this)
                else -> null
            }?.also { it.setRecognitionListener(listener) }
            recService = comp?.packageName ?: if (recognizer != null) "default" else "none"
        } catch (e: Exception) {
            recognizer = null
            recService = "none"
        }
        // Google's own listening window is the most reliable for Urdu on phones like Xiaomi: use it first
        if (googlePopupAvailable() || (recognizer == null && hasPopupRecognizer())) popupMode = true
        // An ElevenLabs key means Hisab records and understands Urdu itself, with no Google needed
        val eleven = Prefs.elevenKey(this)
        if (eleven.isNotBlank()) { cloudEar = CloudEar(eleven); cloudMode = true; popupMode = false }
        showDebug()
        // Use Google's voice even when the phone maker's engine (e.g. Xiaomi) is the default, because it has Urdu
        tts = if (hasGoogleTts()) TextToSpeech(this, { st -> onTtsInit(st) }, GOOGLE_TTS)
              else TextToSpeech(this) { st -> onTtsInit(st) }
    }

    private fun hasGoogleTts(): Boolean = try {
        packageManager.getPackageInfo(GOOGLE_TTS, 0); true
    } catch (e: Exception) { false }

    companion object {
        const val GOOGLE_TTS = "com.google.android.tts"
        const val REQ_SPEECH = 7
        const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
    }

    private fun onTtsInit(st: Int) {
        val t = tts
        if (st == TextToSpeech.SUCCESS && t == null) { // engine answered before the constructor returned
            ui.post { onTtsInit(st) }
            return
        }
        if (st != TextToSpeech.SUCCESS || t == null) {
            status.text = "آواز شروع نہیں ہو سکی۔"
            return
        }
        var r = t.setLanguage(Locale("ur", "PK"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) r = t.setLanguage(Locale("ur"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            status.text = "اس فون میں اردو آواز موجود نہیں۔ نیچے ترتیبات کو دبا کر رکھیں، پھر \"اردو آواز ڈاؤن لوڈ کریں\" دبائیں اور اردو (پاکستان) ڈاؤن لوڈ کریں۔ اس کے بعد حساب دوبارہ کھولیں۔"
            return
        }
        t.setSpeechRate(0.92f)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { ui.post { onSpeechDone() } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { ui.post { onSpeechDone() } }
        })
        ttsReady = true
        if (recognizer == null && !popupMode && !cloudMode) {
            speak("اس فون پر آواز سننے کی سہولت نہیں ملی۔ گوگل ایپ انسٹال کریں۔", null)
            return
        }
        ui.post { openingSequence() }
    }

    private fun speak(text: String, then: (() -> Unit)?) {
        confirmRow.visibility = if (pending != null) View.VISIBLE else View.GONE
        stopListening()
        speaking = true
        afterSpeak = then
        status.text = text
        val r = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.currentTimeMillis()) ?: TextToSpeech.ERROR
        if (r == TextToSpeech.ERROR) ui.postDelayed({ onSpeechDone() }, 400)
    }

    private fun onSpeechDone() {
        if (!speaking) return
        speaking = false
        val next = afterSpeak
        afterSpeak = null
        next?.invoke()
    }

    // ---------------- voice in ----------------

    private fun listen() {
        if (ending || speaking || busy || listening) return
        if (lastInputTyped) { status.text = "لکھ کر بھیجیں، یا بولنے کے لیے سکرین کو چھوئیں"; return }
        if (cloudMode) { listenWithCloud(); return }
        if (popupMode) { listenWithPopup(); return }
        val rec = recognizer ?: return
        listening = true
        status.text = "سن رہا ہوں..."
        ui.removeCallbacks(watchdog)
        ui.postDelayed(watchdog, 12_000) // some phones never answer: don't hang forever
        try {
            rec.startListening(recognizeIntent())
        } catch (e: Exception) {
            listening = false
            ui.removeCallbacks(watchdog)
            onRecognizerProblem(-2)
        }
    }

    private val versionText: String by lazy {
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }
    }

    private val popupApps: String by lazy {
        try {
            packageManager.queryIntentActivities(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0)
                .joinToString(",") { it.activityInfo.packageName.substringAfterLast('.') }.ifEmpty { "none" }
        } catch (e: Exception) { "?" }
    }

    /** Hisab records the sentence itself and ElevenLabs turns it into Urdu text. */
    private fun listenWithCloud() {
        val ear = cloudEar ?: return
        listening = true
        status.text = "سن رہا ہوں..."
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (e: Exception) { }
        ear.start(object : CloudEar.Listener {
            override fun onSpeechStarted() {
                ui.post { if (listening) status.text = "سن رہا ہوں... 🎙" }
            }
            override fun onSilence() {
                ui.post {
                    if (!listening) return@post
                    listening = false
                    onNothingHeard()
                }
            }
            override fun onText(text: String) {
                ui.post {
                    if (!listening) return@post
                    listening = false
                    errorStreak = 0
                    if (text.isBlank()) onNothingHeard() else heard(listOf(text))
                }
            }
            override fun onError(message: String) {
                ui.post {
                    if (!listening) return@post
                    listening = false
                    cloudNote = "| eleven: " + message.take(60)
                    errorStreak++
                    showDebug()
                    when {
                        message.startsWith("ElevenLabs key") ->
                            speak("ElevenLabs کی چابی درست نہیں ہے۔ گھر والوں سے ترتیبات ٹھیک کروائیں۔", null)
                        errorStreak >= 3 ->
                            speak("آواز سمجھنے میں مسئلہ ہو رہا ہے۔ انٹرنیٹ دیکھیں، پھر سکرین کو چھو کر دوبارہ بولیں۔", null)
                        else -> ui.postDelayed({ listen() }, 1000)
                    }
                }
            }
        })
    }

    /** Google's own listening window, used when the background recogniser doesn't work on this phone. */
    private fun listenWithPopup() {
        listening = true
        keepAlive = true
        status.text = "سن رہا ہوں..."
        try {
            startActivityForResult(recognizeIntent(), REQ_SPEECH)
        } catch (e: Exception) {
            listening = false
            keepAlive = false
            popupMode = false
            speak("اس فون پر آواز سننے کی سہولت نہیں ملی۔ گوگل ایپ انسٹال کریں۔", null)
        }
    }

    private fun onListenTimeout() {
        if (!listening || popupMode) return
        listening = false
        try { recognizer?.cancel() } catch (e: Exception) { }
        onRecognizerProblem(-1)
    }

    /** Anything other than "heard nothing": after two in a row, switch to Google's pop-up. */
    private fun onRecognizerProblem(code: Int) {
        lastError = code
        errorStreak++
        showDebug()
        if (errorStreak >= 2 && !popupMode && hasPopupRecognizer()) {
            popupMode = true
            errorStreak = 0
            showDebug()
            ui.postDelayed({ listen() }, 300)
        } else if (errorStreak >= 6) {
            speak("آواز سننے میں مسئلہ ہو رہا ہے۔ گوگل ایپ اپ ڈیٹ کریں، پھر حساب دوبارہ کھولیں۔", null)
        } else {
            ui.postDelayed({ listen() }, 800)
        }
    }

    private fun pickRecognizer(): ComponentName? {
        val found = try {
            packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .mapNotNull { it.serviceInfo }
                .map { ComponentName(it.packageName, it.name) }
        } catch (e: Exception) { emptyList() }
        allServices = found.joinToString(",") { it.packageName.substringAfterLast('.') }
        return found.firstOrNull { it.packageName == GOOGLE_APP }
            ?: found.firstOrNull { it.packageName == GOOGLE_TTS }
            ?: found.firstOrNull()
    }

    private fun hasPopupRecognizer(): Boolean = try {
        packageManager.queryIntentActivities(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0).isNotEmpty()
    } catch (e: Exception) { false }

    /** True when the Google app itself can show its listening window (no app chooser for a blind user). */
    private fun googlePopupAvailable(): Boolean = try {
        packageManager.queryIntentActivities(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).setPackage(GOOGLE_APP), 0
        ).isNotEmpty()
    } catch (e: Exception) { false }

    /** He spoke twice and the recogniser understood nothing: usually this phone's recogniser has no Urdu. */
    private fun onNotUnderstood() {
        if (recService != GOOGLE_APP && !popupMode && hasPopupRecognizer()) {
            popupMode = true
            showDebug()
            listen()
        } else if (recService != GOOGLE_APP) {
            speak("آپ کی آواز آ رہی ہے، لیکن یہ فون اردو نہیں سمجھ پا رہا۔ گوگل ایپ انسٹال کریں، پھر حساب دوبارہ کھولیں۔", null)
        } else {
            speak("معاف کیجیے، سمجھ نہیں آیا۔ ذرا آہستہ اور صاف بولیں۔") { listen() }
        }
    }

    private fun showDebug() {
        val mode = if (popupMode) (if (googlePopupAvailable()) "google popup" else "popup") else "bg"
        val shown = if (cloudMode) "elevenlabs" else "$recService ($mode)"
        debug.text = "v$versionText | mic: $shown | all: $allServices | popup: $popupApps | err: $lastError | not understood: $noMatchTotal $cloudNote"
    }

    private fun recognizeIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            // he speaks softly and quickly: wait longer before deciding he has finished
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "بولیں")
            if (popupMode && googlePopupAvailable()) setPackage(GOOGLE_APP)
        }

    private fun stopListening() {
        ui.removeCallbacks(watchdog)
        if (listening) {
            listening = false
            if (cloudMode) {
                cloudEar?.stop()
            } else if (popupMode) {
                try { finishActivity(REQ_SPEECH) } catch (e: Exception) { }
                keepAlive = false
            } else {
                try { recognizer?.cancel() } catch (e: Exception) { }
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { spokeThisTurn = false }
        override fun onBeginningOfSpeech() { // he started talking: give him time to finish
            spokeThisTurn = true
            if (listening && !popupMode) { ui.removeCallbacks(watchdog); ui.postDelayed(watchdog, 30_000) }
        }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            if (!listening || popupMode) return
            listening = false
            ui.removeCallbacks(watchdog)
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    errorStreak = 0
                    if (error == SpeechRecognizer.ERROR_NO_MATCH && spokeThisTurn) {
                        // it heard him talk but could not turn it into words
                        noMatchTotal++
                        notUnderstood++
                        showDebug()
                        if (notUnderstood >= 2) { notUnderstood = 0; onNotUnderstood() } else listen()
                    } else onNothingHeard()
                }
                // on some phones this recogniser always reports a network error for Urdu: try the next way of listening
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> onRecognizerProblem(error)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    lastError = error
                    showDebug()
                    status.text = "حساب کو مائیک کی اجازت چاہیے۔"
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    try { recognizer?.cancel() } catch (e: Exception) { }
                    onRecognizerProblem(error)
                }
                else -> onRecognizerProblem(error) // includes 12/13: Urdu not available in this recogniser
            }
        }

        override fun onResults(results: Bundle?) {
            if (!listening || popupMode) return
            listening = false
            ui.removeCallbacks(watchdog)
            val list: List<String> = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList()
            if (list.isEmpty() || list[0].isBlank()) onNothingHeard() else heard(list)
        }
    }

    private fun onNothingHeard() {
        silentCount++
        when {
            silentCount >= 6 -> {
                ending = true
                speak("میں بند ہو رہا ہوں۔ جب ضرورت ہو، دوبارہ بلا لیجیے گا۔ اللہ حافظ۔") { finishAndRemoveTask() }
            }
            silentCount == 3 -> speak("میں سن رہا ہوں، جب چاہیں بولیں۔") { listen() }
            else -> listen()
        }
    }

    /** A message written in the box or a tap on yes / no: same brain, same confirmation rules. */
    private fun sendTyped(raw: String) {
        val text = raw.trim()
        if (text.isEmpty() || busy || !ttsReady) return
        lastInputTyped = true
        typeBox.setText("")
        try {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(typeBox.windowToken, 0)
        } catch (e: Exception) { }
        afterSpeak = null
        if (speaking) { speaking = false; tts?.stop() }
        stopListening()
        askBrain("[HE TYPED] $text")
    }

    private fun heard(list: List<String>) {
        lastInputTyped = false
        silentCount = 0
        netErrors = 0
        errorStreak = 0
        try { tone?.startTone(ToneGenerator.TONE_PROP_ACK, 150) } catch (e: Exception) { }
        val best = list[0].trim()
        val others = list.drop(1).map { it.trim() }.filter { it.isNotEmpty() && it != best }
        var msg = "[HE SAID] $best"
        if (others.isNotEmpty()) msg += "\n[OTHER POSSIBLE HEARINGS] " + others.joinToString(" | ")
        askBrain(msg)
    }

    // ---------------- conversation ----------------

    private fun openingSequence() {
        val last = Prefs.lastOpened(this)
        val changes = store.changesSince(last)
        Prefs.setLastOpened(this, System.currentTimeMillis())
        val greet = "خوش آمدید ${Prefs.name(this)}۔"
        if (changes.isEmpty()) {
            val line = if (last == 0L)
                "میں حساب ہوں۔ آپ مجھے اپنے جانوروں، شراکت داروں اور خرچوں کے بارے میں بتا بھی سکتے ہیں اور پوچھ بھی سکتے ہیں۔" +
                    (if (cloudMode) " بیپ کے بعد بولیں، اور بات ختم کر کے بس کہہ دیں۔" else "") + " آپ کو کیا چاہیے؟"
            else
                "پچھلی بار کے بعد کوئی تبدیلی نہیں ہوئی۔ آپ کو کیا چاہیے؟"
            speak("$greet $line") { listen() }
        } else {
            val since = if (last == 0L) "the start" else Store.dateOf(last)
            val msg = "[APP OPENED] Changes since he last used the app ($since):\n" + changes.joinToString("\n")
            speak(greet, null) // greet while the update is being prepared
            askBrain(msg)
        }
    }

    private fun addTurn(role: String, content: String) {
        val n = convo.length()
        if (n > 0 && convo.getJSONObject(n - 1).optString("role") == role) {
            val lastTurn = convo.getJSONObject(n - 1)
            lastTurn.put("content", lastTurn.optString("content") + "\n" + content)
        } else {
            convo.put(JSONObject().put("role", role).put("content", content))
        }
        while (convo.length() > 16) convo.remove(0)
        while (convo.length() > 0 && convo.getJSONObject(0).optString("role") != "user") convo.remove(0)
    }

    private fun askBrain(userMsg: String) {
        busy = true
        if (!speaking) status.text = "سوچ رہا ہوں..."
        addTurn("user", userMsg)
        val system = Prompt.system(this, store, pending, secondAsked)
        val messages = JSONArray(convo.toString())
        val key = Prefs.apiKey(this)
        Thread {
            val result: Result<String> = try {
                Result.success(Brain(key).ask(system, messages))
            } catch (e: Exception) {
                Log.e("Hisab", "brain error", e)
                Result.failure(e)
            }
            ui.post {
                busy = false
                onBrainReply(result)
            }
        }.start()
    }

    private fun onBrainReply(result: Result<String>) {
        if (ending || isFinishing) return
        if (speaking) { // let the greeting finish first
            afterSpeak = { onBrainReply(result) }
            return
        }
        val raw = result.getOrNull()
        if (raw == null) {
            speak(errorMessage(result.exceptionOrNull())) { listen() }
            return
        }
        addTurn("assistant", raw)
        val obj = parseJson(raw)
        if (obj == null) {
            speak("معاف کیجیے، دوبارہ بتائیں۔") { listen() }
            return
        }
        val say = obj.optString("say").ifBlank { "جی؟" }
        when (obj.optString("intent")) {
            "confirm" -> {
                val op = obj.optJSONObject("op")
                if (op == null || !store.isValid(op)) {
                    pending = null
                    speak("معاف کیجیے، پوری بات سمجھ نہیں آئی۔ ذرا دوبارہ بتائیں۔") { listen() }
                } else {
                    pending = op
                    secondAsked = false
                    speak(say) { listen() }
                }
            }
            "yes" -> {
                val op = pending
                when {
                    op == null -> speak(say) { listen() }
                    store.isBigRemoval(op) && !secondAsked -> {
                        secondAsked = true
                        val ask = "یہ بڑی رقم کا ریکارڈ ہے۔ ایک بار پھر بتائیں، کیا واقعی حذف کر دوں؟"
                        replaceLastAssistant(JSONObject().put("say", ask).put("intent", "answer").put("op", JSONObject.NULL).toString())
                        speak(ask) { listen() }
                    }
                    else -> {
                        pending = null
                        secondAsked = false
                        if (store.apply(op)) speak(say) { listen() }
                        else speak("معاف کیجیے، یہ محفوظ نہیں ہو سکا۔ دوبارہ بتائیں۔") { listen() }
                    }
                }
            }
            "no" -> {
                pending = null
                secondAsked = false
                speak(say) { listen() }
            }
            "end" -> {
                ending = true
                speak(say) { finishAndRemoveTask() }
            }
            else -> speak(say) { listen() }
        }
    }

    private fun replaceLastAssistant(content: String) {
        val n = convo.length()
        if (n > 0 && convo.getJSONObject(n - 1).optString("role") == "assistant") {
            convo.getJSONObject(n - 1).put("content", content)
        }
    }

    private fun parseJson(raw: String): JSONObject? {
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        if (s < 0 || e <= s) return null
        return try { JSONObject(raw.substring(s, e + 1)) } catch (x: Exception) { null }
    }

    private fun errorMessage(e: Throwable?): String = when {
        e is BrainException && (e.code == 401 || e.code == 403) ->
            "حساب کی چابی درست نہیں ہے۔ گھر والوں سے ترتیبات ٹھیک کروائیں۔"
        e is BrainException && e.body.contains("credit", ignoreCase = true) ->
            "حساب کے اکاؤنٹ میں پیسے ختم ہو گئے ہیں۔ گھر والوں کو بتائیں۔"
        e is BrainException && (e.code == 429 || e.code >= 500) ->
            "ابھی سرور مصروف ہے۔ ذرا رک کر دوبارہ بولیں۔"
        e is BrainException ->
            "کچھ مسئلہ ہو گیا ہے۔ دوبارہ بولیں۔"
        else ->
            "انٹرنیٹ سے رابطہ نہیں ہو سکا۔ دوبارہ بولیں۔"
    }
}
