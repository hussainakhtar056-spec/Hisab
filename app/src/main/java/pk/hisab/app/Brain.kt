package pk.hisab.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class BrainException(val code: Int, val body: String) : Exception("HTTP $code")

/** Talks to Claude through the Anthropic API. Call from a background thread. */
class Brain(private val apiKey: String) {

    fun ask(system: String, messages: JSONArray): String {
        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("content-type", "application/json")
            conn.setRequestProperty("x-api-key", apiKey)
            conn.setRequestProperty("anthropic-version", "2023-06-01")

            val body = JSONObject()
                .put("model", MODEL)
                .put("max_tokens", 800)
                .put("system", system)
                .put("messages", messages)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw BrainException(code, text)

            val content = JSONObject(text).getJSONArray("content")
            val out = StringBuilder()
            for (i in 0 until content.length()) {
                val c = content.getJSONObject(i)
                if (c.optString("type") == "text") out.append(c.optString("text"))
            }
            return out.toString()
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val MODEL = "claude-haiku-5-5"
    }
}
