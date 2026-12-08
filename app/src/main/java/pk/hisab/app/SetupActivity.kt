package pk.hisab.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** One-time setup, done by the family: the API key, his name, the Urdu voice and backups. */
class SetupActivity : Activity() {

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        fun label(text: String, size: Float = 17f): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(Color.WHITE)
            setPadding(0, dp(16), 0, dp(6))
        }

        fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
            this.text = text
            textSize = 16f
            setOnClickListener { onClick() }
        }

        root.addView(label("حساب کی ترتیبات", 26f))
        root.addView(label("یہ صفحہ گھر والوں کے لیے ہے۔ ایک بار ترتیب دیں، اس کے بعد سب کچھ آواز سے چلے گا۔", 15f))

        root.addView(label("اینتھروپک کی چابی (API key)"))
        val keyBox = EditText(this).apply {
            setText(Prefs.apiKey(this@SetupActivity))
            hint = "sk-ant-..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textDirection = View.TEXT_DIRECTION_LTR
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            isSingleLine = true
        }
        root.addView(keyBox)

        root.addView(label("استعمال کرنے والے کا نام"))
        val nameBox = EditText(this).apply {
            setText(Prefs.name(this@SetupActivity))
            setTextColor(Color.WHITE)
            isSingleLine = true
        }
        root.addView(nameBox)

        root.addView(label("ElevenLabs کی چابی (اختیاری)"))
        root.addView(label("اگر حساب گوگل کے ذریعے آواز نہ سن سکے تو یہ چابی ڈالیں۔ پھر حساب خود ریکارڈ کر کے ElevenLabs سے اردو سمجھے گا۔", 14f))
        val elevenBox = EditText(this).apply {
            setText(Prefs.elevenKey(this@SetupActivity))
            hint = "sk_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textDirection = View.TEXT_DIRECTION_LTR
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            isSingleLine = true
        }
        root.addView(elevenBox)

        root.addView(button("محفوظ کریں اور شروع کریں") {
            val key = keyBox.text.toString().trim()
            if (!key.startsWith("sk-")) {
                Toast.makeText(this, "درست چابی لکھیں، یہ sk- سے شروع ہوتی ہے۔", Toast.LENGTH_LONG).show()
            } else {
                Prefs.save(this, key, nameBox.text.toString(), elevenBox.text.toString())
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
        })

        root.addView(label("اردو آواز", 19f))
        root.addView(label("اگر حساب اردو میں نہیں بولتا تو یہاں سے اردو آواز ڈاؤن لوڈ کریں۔", 15f))
        root.addView(button("اردو آواز ڈاؤن لوڈ کریں") {
            val google = MainActivity.GOOGLE_TTS
            val hasGoogle = try { packageManager.getPackageInfo(google, 0); true } catch (e: Exception) { false }
            val attempts = if (hasGoogle) listOf(
                Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(google),
                Intent("com.android.settings.TTS_SETTINGS")
            ) else listOf(
                // Google's voice app is missing: open it in the Play Store
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$google")),
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://play.google.com/store/apps/details?id=$google"))
            )
            for (i in attempts) {
                try { startActivity(i); break } catch (e: Exception) { }
            }
        })

        root.addView(label("بیک اپ", 19f))
        root.addView(label("سارا ریکارڈ واٹس ایپ یا ای میل پر محفوظ کرنے کے لیے بھیجیں۔", 15f))
        root.addView(button("ریکارڈ کا بیک اپ بھیجیں") {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Hisab backup " + Store.today())
                putExtra(Intent.EXTRA_TEXT, Store(this@SetupActivity).exportText())
            }
            startActivity(Intent.createChooser(send, "بیک اپ بھیجیں"))
        })

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F2A1C"))
            addView(root)
        }
        setContentView(scroll)
    }
}
