package com.mizomnz.skyvoice

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

enum class AiProvider(val id: String, val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    GEMINI(
        id = "gemini",
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash"
    ),
    NVIDIA(
        id = "nvidia",
        displayName = "NVIDIA NIM",
        defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
        defaultModel = "meta/llama-3.3-70b-instruct"
    ),
    CUSTOM(
        id = "custom",
        displayName = "OpenAI-Compatible / Custom",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini"
    );

    companion object {
        fun fromId(id: String?): AiProvider =
            entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class AiSettings(
    val provider: AiProvider,
    val apiKey: String,
    val model: String,
    val baseUrl: String
) {
    companion object {
        fun load(prefs: SharedPreferences): AiSettings {
            val provider = AiProvider.fromId(prefs.getString("ai_provider", AiProvider.GEMINI.id))
            // Migrate v1 "api_key" if present and provider-specific key is empty
            val legacyKey = prefs.getString("api_key", "").orEmpty()
            val keyPref = "api_key_${provider.id}"
            val apiKey = prefs.getString(keyPref, "").orEmpty().ifBlank {
                if (provider == AiProvider.GEMINI) legacyKey else ""
            }
            val model = prefs.getString("model_${provider.id}", "").orEmpty()
                .ifBlank { provider.defaultModel }
            val baseUrl = prefs.getString("base_url_${provider.id}", "").orEmpty()
                .ifBlank { provider.defaultBaseUrl }
            return AiSettings(provider, apiKey, model, baseUrl)
        }

        fun save(prefs: SharedPreferences, settings: AiSettings) {
            prefs.edit()
                .putString("ai_provider", settings.provider.id)
                .putString("api_key_${settings.provider.id}", settings.apiKey)
                .putString("model_${settings.provider.id}", settings.model)
                .putString("base_url_${settings.provider.id}", settings.baseUrl)
                .apply()
        }
    }
}

data class ChatTurn(
    val role: String, // "user" or "assistant"
    val text: String
)

data class AiDecision(
    val reply: String,
    val action: String,
    val app: String = "",
    val text: String = "",
    val url: String = "",
    val direction: String = "",
    val target: String = ""
)

object AiClient {

    fun ask(
        context: Context,
        settings: AiSettings,
        history: List<ChatTurn>,
        userText: String,
        screenContext: String?
    ): AiDecision {
        val requiresKey = settings.provider != AiProvider.CUSTOM ||
            !settings.baseUrl.contains("localhost") && !settings.baseUrl.contains("127.0.0.1") && !settings.baseUrl.contains("192.168.")
        if (requiresKey && settings.apiKey.isBlank()) {
            throw IllegalStateException(context.getString(R.string.no_key_for_provider, settings.provider.displayName))
        }

        val promptWithScreen = if (!screenContext.isNullOrBlank()) {
            "[Current screen context:\n$screenContext\n]\n\nUser: $userText"
        } else {
            userText
        }

        val raw = when (settings.provider) {
            AiProvider.GEMINI -> callGemini(settings, history, promptWithScreen)
            AiProvider.NVIDIA, AiProvider.CUSTOM -> callOpenAiCompatible(settings, history, promptWithScreen)
        }

        return parseDecision(raw)
    }

    private fun callGemini(
        settings: AiSettings,
        history: List<ChatTurn>,
        userPrompt: String
    ): String {
        val base = settings.baseUrl.trimEnd('/')
        val endpoint = "$base/models/${settings.model}:generateContent"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("x-goog-api-key", settings.apiKey)
            setRequestProperty("Content-Type", "application/json")
        }

        val contents = JSONArray()
        for (turn in history.takeLast(10)) {
            val geminiRole = if (turn.role == "assistant") "model" else "user"
            contents.put(
                JSONObject()
                    .put("role", geminiRole)
                    .put("parts", JSONArray().put(JSONObject().put("text", turn.text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
        )

        val body = JSONObject()
            .put(
                "systemInstruction", JSONObject().put(
                    "parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))
                )
            )
            .put("contents", contents)
            .put(
                "generationConfig", JSONObject()
                    .put("temperature", 0.25)
                    .put("responseMimeType", "application/json")
            )

        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code !in 200..299) {
            val message = try {
                JSONObject(response).getJSONObject("error").optString("message", response)
            } catch (_: Exception) {
                "HTTP $code: $response"
            }
            throw RuntimeException(message)
        }

        return JSONObject(response)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }

    private fun callOpenAiCompatible(
        settings: AiSettings,
        history: List<ChatTurn>,
        userPrompt: String
    ): String {
        val rawBase = settings.baseUrl.trimEnd('/')
        val endpoint = if (rawBase.endsWith("/chat/completions")) {
            rawBase
        } else {
            "$rawBase/chat/completions"
        }

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 60_000
            if (settings.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
            }
            setRequestProperty("Content-Type", "application/json")
        }

        val messages = JSONArray().put(
            JSONObject()
                .put("role", "system")
                .put("content", SYSTEM_PROMPT)
        )
        for (turn in history.takeLast(10)) {
            messages.put(
                JSONObject()
                    .put("role", turn.role)
                    .put("content", turn.text)
            )
        }
        messages.put(
            JSONObject()
                .put("role", "user")
                .put("content", userPrompt)
        )

        val body = JSONObject()
            .put("model", settings.model)
            .put("messages", messages)
            .put("temperature", 0.25)
            .put("max_tokens", 512)

        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code !in 200..299) {
            val message = try {
                val err = JSONObject(response)
                err.optJSONObject("error")?.optString("message")
                    ?: err.optString("detail").ifBlank { response }
            } catch (_: Exception) {
                "HTTP $code: $response"
            }
            throw RuntimeException(message)
        }

        val choice = JSONObject(response)
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
        return choice.optString("content", "").trim()
    }

    private fun parseDecision(raw: String): AiDecision {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val jsonStr = extractFirstJsonObject(cleaned) ?: return AiDecision(
            reply = cleaned.ifBlank { "Done." },
            action = "none"
        )

        return try {
            val obj = JSONObject(jsonStr)
            AiDecision(
                reply = obj.optString("reply", ""),
                action = obj.optString("action", "none"),
                app = obj.optString("app", ""),
                text = obj.optString("text", ""),
                url = obj.optString("url", ""),
                direction = obj.optString("direction", ""),
                target = obj.optString("target", "")
            )
        } catch (_: Exception) {
            AiDecision(reply = cleaned, action = "none")
        }
    }

    private fun extractFirstJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until text.length) {
            val c = text[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inString) {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (c == '{') depth++
                else if (c == '}') {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return null
    }

    private val SYSTEM_PROMPT = """
You are SkyVoice, a helpful voice assistant built into an Android phone.
The user's message is a transcription of speech and may contain minor typos; infer the intent.
If "[Current screen context: ...]" is provided, it shows the app and visible text currently on the user's phone screen.
Reply ONLY with a single valid JSON object (no markdown, no code fences):
{"reply": "<short spoken response>", "action": "<none|open_app|type_text|click_text|scroll|navigate|download|stop_listening>", "app": "<app name or empty>", "text": "<text to type or element text to tap>", "url": "<http(s) url or empty>", "direction": "<up|down or empty>", "target": "<back|home|recents or empty>"}

Action rules:
- "open_app": open/launch an app. Put the app name in "app".
- "type_text": write/send/type a message into the currently focused field. Put the exact text in "text".
- "click_text": tap a visible button/item on the current screen matching "text".
- "scroll": scroll the current screen. Set "direction" to "down" or "up".
- "navigate": press a system navigation button. Set "target" to "back", "home", or "recents".
- "download": download a file from an http(s) URL. Put the URL in "url".
- "stop_listening": user asks to stop, pause, mute, or say goodbye in continuous talk mode.
- "none": questions, summarizing the current screen, chatting, or anything else.

Style rules:
- Keep "reply" concise and natural because it is spoken aloud by text-to-speech.
- Match the language the user speaks in.
""".trimIndent()
}
