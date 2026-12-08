package pk.hisab.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.sqrt

/**
 * Listens without Google: records one sentence from the microphone, stops when he goes quiet,
 * and turns it into Urdu text with ElevenLabs Scribe. Works on any phone (Xiaomi included).
 * Callbacks arrive on a background thread.
 */
class CloudEar(private val apiKey: String) {

    interface Listener {
        fun onSpeechStarted()
        fun onText(text: String)
        fun onSilence()
        fun onError(message: String)
    }

    @Volatile private var active = false
    @Volatile private var doneText: String? = null
    @Volatile private var checking = false

    fun start(listener: Listener) {
        active = true
        doneText = null
        checking = false
        Thread { record(listener) }.start()
    }

    fun stop() {
        active = false
    }

    @SuppressLint("MissingPermission") // the activity asks for the microphone before listening
    private fun record(l: Listener) {
        val rate = 16_000
        val frame = 320 // 20 ms
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, frame * 2 * 10))
        } catch (e: Exception) {
            active = false; l.onError("mic: " + e.message); return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release(); active = false; l.onError("mic not ready"); return
        }

        val pcm = ByteArrayOutputStream()
        val preRoll = ArrayDeque<ShortArray>()
        val buf = ShortArray(frame)
        var noise = 0.0
        var calib = 0
        var started = false
        var heardNothing = false
        var loudRun = 0
        var waitedMs = 0
        var speechMs = 0
        var quietMs = 0
        var checkedBytes = 0
        try {
            rec.startRecording()
            while (active && doneText == null) {
                val n = rec.read(buf, 0, frame)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) { val v = buf[i].toDouble(); sum += v * v }
                val rms = sqrt(sum / n)
                val chunk = buf.copyOf(n)

                if (calib < 15) { // first 300 ms: learn the room's background noise
                    noise += rms; calib++
                    if (calib == 15) noise = minOf(noise / 15, 900.0)
                    preRoll.addLast(chunk)
                    continue
                }
                val threshold = maxOf(noise * 2.5, 350.0)
                if (!started) {
                    preRoll.addLast(chunk)
                    if (preRoll.size > 25) preRoll.removeFirst()
                    loudRun = if (rms > threshold) loudRun + 1 else 0
                    waitedMs += 20
                    if (loudRun >= 3) {
                        started = true
                        l.onSpeechStarted()
                        for (f in preRoll) writeShorts(pcm, f)
                        preRoll.clear()
                    } else if (waitedMs > 10_000) {
                        heardNothing = true
                        break
                    }
                } else {
                    writeShorts(pcm, chunk)
                    speechMs += 20
                    quietMs = if (rms < threshold * 0.7) quietMs + 20 else 0
                    // At each pause, check in the background whether his last word was "bas" (= I have finished).
                    // Recording carries on meanwhile, so nothing he says after the pause is lost.
                    if (quietMs >= 1_200 && !checking && pcm.size() > checkedBytes + 16_000) {
                        checkedBytes = pcm.size()
                        val snapshot = pcm.toByteArray()
                        checking = true
                        Thread {
                            try {
                                val t = transcribe(wav(snapshot, rate))
                                if (endsWithBas(t)) doneText = stripBas(t)
                            } catch (e: Exception) {
                            } finally {
                                checking = false
                            }
                        }.start()
                    }
                    // if he forgets to say "bas", answer after a long silence anyway
                    if (quietMs >= FINAL_QUIET_MS || speechMs >= 60_000) break
                }
            }
        } catch (e: Exception) {
            try { rec.release() } catch (x: Exception) { }
            if (active) { active = false; l.onError("mic: " + e.message) }
            return
        }
        try { rec.stop() } catch (e: Exception) { }
        rec.release()

        if (!active) return // cancelled while listening
        active = false
        if (heardNothing) { l.onSilence(); return }
        val said = doneText
        if (said != null) { l.onText(said); return }
        try {
            l.onText(stripBas(transcribe(wav(pcm.toByteArray(), rate))))
        } catch (e: Exception) {
            l.onError(e.message ?: "error")
        }
    }

    private fun transcribe(wav: ByteArray): String {
        var lastError = ""
        val models = workingModel?.let { listOf(it) } ?: listOf("scribe_v3", "scribe_v2", "scribe_v1")
        for (model in models) {
            val (code, body) = post(model, wav)
            if (code in 200..299) {
                workingModel = model
                return JSONObject(body).optString("text").trim()
            }
            if (code == 401 || code == 403) throw Exception("ElevenLabs key $code")
            lastError = "$code " + body.take(100)
            if (code != 400 && code != 404 && code != 422) break // only a wrong model name is worth another try
        }
        throw Exception(lastError)
    }

    private fun post(model: String, wav: ByteArray): Pair<Int, String> {
        val boundary = "----hisab" + System.currentTimeMillis()
        val conn = URL("https://api.elevenlabs.io/v1/speech-to-text").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("xi-api-key", apiKey)
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { out ->
                for ((name, value) in listOf("model_id" to model, "language_code" to "ur")) {
                    out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
                out.write(wav)
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun writeShorts(out: ByteArrayOutputStream, a: ShortArray) {
        for (s in a) {
            val v = s.toInt()
            out.write(v and 0xff)
            out.write((v shr 8) and 0xff)
        }
    }

    private fun wav(pcm: ByteArray, rate: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun int32(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff); out.write((v shr 16) and 0xff); out.write((v shr 24) and 0xff) }
        fun int16(v: Int) { out.write(v and 0xff); out.write((v shr 8) and 0xff) }
        out.write("RIFF".toByteArray()); int32(36 + pcm.size); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); int32(16); int16(1); int16(1); int32(rate); int32(rate * 2); int16(2); int16(16)
        out.write("data".toByteArray()); int32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    companion object {
        @Volatile private var workingModel: String? = null
        const val FINAL_QUIET_MS = 6_000

        private val BAS_AT_END = Regex("(^|\\s)(بس|bas|Bas|BAS|बस)[\\s۔.!،,?؟]*$")

        fun endsWithBas(t: String): Boolean = BAS_AT_END.containsMatchIn(t.trim())

        fun stripBas(t: String): String {
            var out = t.trim()
            while (BAS_AT_END.containsMatchIn(out)) out = out.replace(BAS_AT_END, "").trim()
            return out
        }
    }
}
