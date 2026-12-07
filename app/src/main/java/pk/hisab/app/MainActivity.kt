package pk.hisab.app

import android.Manifest
import android.app.Activity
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
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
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
        tts?.stop()
        speaking = false
        afterSpeak = null
        stopListening()
        // every "Hey Google, open Hisab" starts fresh with the greeting
        if (!keepAlive && !isChangingConfigurations) finish()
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
        root.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(settings, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.setOnClickListener { onScreenTap() }
        status.setOnClickListener { onScreenTap() }
        setContentView(root)
    }

    private fun onScreenTap() {
        if (!started || !ttsReady || ending) return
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
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(listener) }
        }
        // Use Google's voice even when the phone maker's engine (e.g. Xiaomi) is the default, because it has Urdu
        tts = if (hasGoogleTts()) TextToSpeech(this, { st -> onTtsInit(st) }, GOOGLE_TTS)
              else TextToSpeech(this) { st -> onTtsInit(st) }
    }

    private fun hasGoogleTts(): Boolean = try {
        packageManager.getPackageInfo(GOOGLE_TTS, 0); true
    } catch (e: Exception) { false }

    companion object {
        const val GOOGLE_TTS = "com.google.android.tts"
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
        if (recognizer == null) {
            speak("اس فون پر آواز سننے کی سہولت نہیں ملی۔ گوگل ایپ انسٹال کریں۔", null)
            return
        }
        ui.post { openingSequence() }
    }

    private fun speak(text: String, then: (() -> Unit)?) {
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
        if (ending || speaking || busy) return
        val rec = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ur-PK")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            // he speaks softly and quickly: wait longer before deciding he has finished
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        listening = true
        status.text = "سن رہا ہوں..."
        try {
            rec.startListening(intent)
        } catch (e: Exception) {
            listening = false
            ui.postDelayed({ listen() }, 1000)
        }
    }

    private fun stopListening() {
        if (listening) {
            listening = false
            try { recognizer?.cancel() } catch (e: Exception) { }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            if (!listening) return
            listening = false
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onNothingHeard()
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    netErrors++
                    if (netErrors >= 3) speak("انٹرنیٹ نہیں مل رہا۔ انٹرنیٹ آنے پر سکرین کو چھو کر دوبارہ بولیں۔", null)
                    else ui.postDelayed({ listen() }, 1500)
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> status.text = "حساب کو مائیک کی اجازت چاہیے۔"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    try { recognizer?.cancel() } catch (e: Exception) { }
                    ui.postDelayed({ listen() }, 1000)
                }
                12, 13 -> speak("اس فون پر اردو سننے کی سہولت ابھی دستیاب نہیں۔", null) // language not supported / unavailable
                else -> ui.postDelayed({ listen() }, 800)
            }
        }

        override fun onResults(results: Bundle?) {
            if (!listening) return
            listening = false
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

    private fun heard(list: List<String>) {
        silentCount = 0
        netErrors = 0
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
                "میں حساب ہوں۔ آپ مجھے اپنے جانوروں، شراکت داروں اور خرچوں کے بارے میں بتا بھی سکتے ہیں اور پوچھ بھی سکتے ہیں۔ آپ کو کیا چاہیے؟"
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
