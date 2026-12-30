package com.mizomnz.skyvoice

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mizomnz.skyvoice.databinding.ActivityMainBinding
import com.mizomnz.skyvoice.databinding.DialogSettingsBinding
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening() else log(getString(R.string.need_mic))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.getDefault()
            }
        }

        binding.micButton.setOnClickListener { tryStartListening() }
        binding.sendButton.setOnClickListener {
            val text = binding.commandInput.text.toString().trim()
            if (text.isNotEmpty()) {
                binding.commandInput.setText("")
                processCommand(text)
            }
        }
        binding.settingsButton.setOnClickListener { showSettings() }

        log(getString(R.string.welcome))
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        tts?.shutdown()
        io.shutdown()
        super.onDestroy()
    }

    // ---------- voice ----------

    private fun tryStartListening() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) startListening() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            log("Speech recognition is not available on this device.")
            return
        }
        binding.micButton.isEnabled = false
        log(getString(R.string.listening))

        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (partial != null) binding.commandInput.setText(partial)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onEndOfSpeech() {
                mainHandler.post { binding.micButton.isEnabled = true }
            }

            override fun onError(error: Int) {
                mainHandler.post {
                    binding.micButton.isEnabled = true
                    log(getString(R.string.voice_error, error))
                }
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                mainHandler.post {
                    binding.micButton.isEnabled = true
                    if (!text.isNullOrBlank()) {
                        binding.commandInput.setText(text)
                        processCommand(text)
                    }
                }
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.speak_prompt))
        }
        rec.startListening(intent)
    }

    // ---------- command processing ----------

    private fun processCommand(text: String) {
        log("You: $text")
        io.execute {
            val key = prefs().getString("api_key", "").orEmpty()
            if (key.isBlank()) {
                postLog(getString(R.string.no_key))
                return@execute
            }
            try {
                val result = askGemini(key, text)
                postLog(result)
            } catch (e: Exception) {
                postLog(getString(R.string.ai_error, e.message ?: "unknown error"))
            }
        }
    }

    private fun askGemini(key: String, text: String): String {
        val url = URL(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        )
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("x-goog-api-key", key)
            setRequestProperty("Content-Type", "application/json")
        }

        val body = JSONObject()
            .put(
                "systemInstruction", JSONObject().put(
                    "parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            .put(
                "contents", JSONArray().put(
                    JSONObject().put(
                        "parts", JSONArray().put(JSONObject().put("text", text))
                    )
                )
            )
            .put(
                "generationConfig", JSONObject()
                    .put("temperature", 0.2)
                    .put("responseMimeType", "application/json")
            )

        conn.outputStream.use { it.write(body.toString().toByteArray()) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code !in 200..299) {
            val message = try {
                JSONObject(response)
                    .getJSONObject("error").optString("message", response)
            } catch (e: Exception) {
                "HTTP $code"
            }
            throw RuntimeException(message)
        }

        val raw = JSONObject(response)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        handleAiResult(raw)
        return raw
    }

    private fun handleAiResult(raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            // model returned free text instead of JSON — just speak it
            speak(raw)
            postLog("Bot: $raw")
            return
        }

        val reply = obj.optString("reply", "")
        val action = obj.optString("action", "none")

        if (reply.isNotBlank()) {
            postLog("Bot: $reply")
            speak(reply)
        }

        when (action) {
            "open_app" -> launchApp(obj.optString("app", ""))
            "type_text" -> {
                val text = obj.optString("text", "")
                val service = TypeAccessibilityService.instance
                if (text.isNotBlank() && service != null && service.setTextOnFocused(text)) {
                    postLog(getString(R.string.a11y_typed))
                } else {
                    postLog(getString(R.string.a11y_hint))
                }
            }
            "download" -> enqueueDownload(obj.optString("url", ""))
            else -> Unit // "none" or anything else: reply only
        }
    }

    // ---------- actions ----------

    private fun launchApp(name: String) {
        if (name.isBlank()) return
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(query, 0)
        val match = apps.firstOrNull {
            it.loadLabel(packageManager).toString().contains(name, ignoreCase = true)
        }
        if (match == null) {
            postLog(getString(R.string.app_not_found, name))
            return
        }
        postLog(getString(R.string.opening_app, match.loadLabel(packageManager)))
        val launch = packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)
        if (launch != null) startActivity(launch)
    }

    private fun enqueueDownload(url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            postLog(getString(R.string.download_failed, "not a valid http(s) URL"))
            return
        }
        val fileName = url.substringAfterLast('/').substringBefore('?').ifBlank { "download" }
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setMimeType("application/octet-stream")
            setDescription(fileName)
            setTitle(fileName)
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        postLog(getString(R.string.download_started))
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "skyvoice")
    }

    // ---------- ui helpers ----------

    private fun log(message: String) {
        binding.logText.append(message + "\n\n")
        binding.logScroll.post {
            binding.logScroll.fullScroll(android.view.View.FOCUS_DOWN)
        }
    }

    private fun postLog(message: String) {
        mainHandler.post { log(message) }
    }

    private fun prefs() =
        getSharedPreferences("skyvoice_prefs", Context.MODE_PRIVATE)

    private fun showSettings() {
        val dialogBinding = DialogSettingsBinding.inflate(layoutInflater)
        dialogBinding.apiKeyInput.setText(prefs().getString("api_key", ""))
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                prefs().edit()
                    .putString("api_key", dialogBinding.apiKeyInput.text.toString().trim())
                    .apply()
                Toast.makeText(this, R.string.key_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val SYSTEM_PROMPT = """
You are SkyVoice, a voice assistant built into an Android phone.
The user's message is a transcription of speech and may contain typos; infer the intent.
You can perform these actions on the phone. Reply ONLY with a single valid JSON object, no markdown, no code fences:
{"reply": "<short spoken response to the user>", "action": "<none|open_app|type_text|download>", "app": "<app name or empty>", "text": "<text to type or empty>", "url": "<url to download or empty>"}

Rules:
- "open_app": user wants to open/launch/start an app. Put the app's real name in "app".
- "type_text": user wants to write/send/type a message somewhere. Put the exact message in "text". The phone will insert it into whatever text field is currently focused, so tell the user in "reply" to keep the target app's chat/field open and focused.
- "download": user wants to download a file or a link. Put the full http(s) URL in "url". If the user names a file but gives no URL, ask for the link in "reply" and use action "none".
- "none": questions, chat, anything else. Just answer in "reply".
- Keep "reply" short and natural — it is spoken aloud by text-to-speech.
- Match the language the user speaks in.
""".trimIndent()
    }
}
