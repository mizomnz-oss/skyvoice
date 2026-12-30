package com.mizomnz.skyvoice

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class AssistantState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING
}

data class ChatMessage(
    val id: Long,
    val isUser: Boolean,
    val text: String,
    val badge: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

class SkyVoiceService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SkyVoiceService = this@SkyVoiceService
    }

    interface Listener {
        fun onStateChanged(state: AssistantState, partialText: String)
        fun onMessagesChanged(messages: List<ChatMessage>)
        fun onSettingsChanged(continuousTalk: Boolean, overlayEnabled: Boolean)
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val idGen = AtomicLong(1L)

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val messages = mutableListOf<ChatMessage>()
    private val history = mutableListOf<ChatTurn>()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    var state: AssistantState = AssistantState.IDLE
        private set
    var partialText: String = ""
        private set
    var continuousTalk: Boolean = false
        private set
    var overlayEnabled: Boolean = false
        private set

    private var windowManager: WindowManager? = null
    private var capsuleView: View? = null
    private var capsuleParams: WindowManager.LayoutParams? = null
    private var isForegroundStarted = false
    private var continuousRetryRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        val p = prefs()
        continuousTalk = p.getBoolean("continuous_talk", false)
        overlayEnabled = p.getBoolean("overlay_enabled", false)

        createNotificationChannel()
        initTts()

        if (messages.isEmpty()) {
            messages.add(
                ChatMessage(
                    id = idGen.getAndIncrement(),
                    isUser = false,
                    text = getString(R.string.welcome_v2),
                    badge = "SkyVoice v2"
                )
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()

        when (intent?.action) {
            ACTION_TOGGLE_LISTEN -> toggleListen()
            ACTION_TOGGLE_CONTINUOUS -> setContinuousTalkEnabled(!continuousTalk)
            ACTION_SHOW_OVERLAY -> setOverlayCapsuleEnabled(true)
            ACTION_HIDE_OVERLAY -> setOverlayCapsuleEnabled(false)
            ACTION_STOP_SERVICE -> {
                stopAllAudio()
                removeCapsule()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (overlayEnabled && Settings.canDrawOverlays(this) && capsuleView == null) {
            showCapsule()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        destroyRecognizer()
        tts?.shutdown()
        tts = null
        removeCapsule()
        io.shutdownNow()
        super.onDestroy()
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
        listener.onStateChanged(state, partialText)
        listener.onMessagesChanged(messages.toList())
        listener.onSettingsChanged(continuousTalk, overlayEnabled)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun getMessagesSnapshot(): List<ChatMessage> = messages.toList()

    fun clearChat() {
        messages.clear()
        history.clear()
        messages.add(
            ChatMessage(
                id = idGen.getAndIncrement(),
                isUser = false,
                text = getString(R.string.chat_cleared),
                badge = "New chat"
            )
        )
        notifyMessages()
    }

    fun setContinuousTalkEnabled(enabled: Boolean) {
        continuousTalk = enabled
        prefs().edit().putBoolean("continuous_talk", enabled).apply()
        notifySettings()
        updateNotification()
        if (!enabled && state == AssistantState.LISTENING) {
            // Keep current listen or let user finish, just cancel pending retries
            continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        }
    }

    fun setOverlayCapsuleEnabled(enabled: Boolean) {
        overlayEnabled = enabled
        prefs().edit().putBoolean("overlay_enabled", enabled).apply()
        if (enabled && Settings.canDrawOverlays(this)) {
            showCapsule()
        } else {
            removeCapsule()
        }
        notifySettings()
    }

    fun toggleListen() {
        when (state) {
            AssistantState.LISTENING -> stopListeningOnly()
            AssistantState.SPEAKING -> {
                tts?.stop()
                startListening()
            }
            AssistantState.THINKING -> Unit
            AssistantState.IDLE -> startListening()
        }
    }

    fun startListening() {
        mainHandler.post {
            continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                addBotMessage(getString(R.string.need_mic), "Permission")
                setState(AssistantState.IDLE)
                return@post
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                addBotMessage(getString(R.string.speech_unavailable), "Error")
                setState(AssistantState.IDLE)
                return@post
            }

            ensureForeground()
            tts?.stop()
            destroyRecognizer()

            partialText = ""
            setState(AssistantState.LISTENING)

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
                    if (!partial.isNullOrBlank()) {
                        partialText = partial
                        notifyState()
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onEndOfSpeech() {
                    // Wait for onResults or onError
                }

                override fun onError(error: Int) {
                    destroyRecognizer()
                    val recoverable = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY

                    if (continuousTalk && recoverable) {
                        partialText = ""
                        setState(AssistantState.IDLE)
                        scheduleContinuousListen(650L)
                    } else {
                        if (error != SpeechRecognizer.ERROR_CLIENT) {
                            addBotMessage(getString(R.string.voice_error, error), "Voice")
                        }
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                            error == SpeechRecognizer.ERROR_AUDIO
                        ) {
                            setContinuousTalkEnabled(false)
                        }
                        partialText = ""
                        setState(AssistantState.IDLE)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    destroyRecognizer()
                    partialText = ""
                    if (!text.isNullOrBlank()) {
                        sendTextCommand(text)
                    } else if (continuousTalk) {
                        setState(AssistantState.IDLE)
                        scheduleContinuousListen(500L)
                    } else {
                        setState(AssistantState.IDLE)
                    }
                }
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.speak_prompt))
            }
            rec.startListening(intent)
        }
    }

    fun stopListeningOnly() {
        mainHandler.post {
            continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            destroyRecognizer()
            partialText = ""
            setState(AssistantState.IDLE)
        }
    }

    fun stopAllAudio() {
        mainHandler.post {
            continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
            destroyRecognizer()
            tts?.stop()
            partialText = ""
            setState(AssistantState.IDLE)
        }
    }

    fun sendTextCommand(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        mainHandler.post {
            addUserMessage(text)
            setState(AssistantState.THINKING)
        }

        val screenContext = TypeAccessibilityService.instance?.readScreenSummary()
        val settings = AiSettings.load(prefs())
        val historySnapshot = synchronized(history) { history.toList() }

        io.execute {
            try {
                val decision = AiClient.ask(
                    context = this,
                    settings = settings,
                    history = historySnapshot,
                    userText = text,
                    screenContext = screenContext
                )

                synchronized(history) {
                    history.add(ChatTurn("user", text))
                    history.add(ChatTurn("assistant", decision.reply.ifBlank { decision.action }))
                    if (history.size > 20) {
                        history.subList(0, history.size - 20).clear()
                    }
                }

                mainHandler.post {
                    handleDecision(decision, settings.provider.displayName)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    addBotMessage(
                        getString(R.string.ai_error, e.message ?: "unknown error"),
                        "Error"
                    )
                    setState(AssistantState.IDLE)
                    if (continuousTalk) {
                        scheduleContinuousListen(1200L)
                    }
                }
            }
        }
    }

    private fun handleDecision(decision: AiDecision, providerLabel: String) {
        val actionBadge = executeAction(decision)
        val badge = actionBadge ?: providerLabel

        if (decision.action == "stop_listening") {
            setContinuousTalkEnabled(false)
        }

        val reply = decision.reply.trim()
        if (reply.isNotEmpty()) {
            addBotMessage(reply, badge)
            speak(reply)
        } else {
            setState(AssistantState.IDLE)
            if (continuousTalk && decision.action != "stop_listening") {
                scheduleContinuousListen(450L)
            }
        }
    }

    private fun executeAction(decision: AiDecision): String? {
        val a11y = TypeAccessibilityService.instance
        return when (decision.action) {
            "open_app" -> {
                val launched = launchApp(decision.app)
                if (launched != null) "Opened $launched" else "App not found"
            }
            "type_text" -> {
                if (decision.text.isNotBlank() && a11y != null && a11y.setTextOnFocused(decision.text)) {
                    "Typed text"
                } else {
                    addBotMessage(getString(R.string.a11y_hint), "Accessibility")
                    "Needs Accessibility"
                }
            }
            "click_text" -> {
                if (decision.text.isNotBlank() && a11y != null && a11y.clickByText(decision.text)) {
                    "Tapped \"${decision.text}\""
                } else {
                    "Tap failed"
                }
            }
            "scroll" -> {
                val down = !decision.direction.equals("up", ignoreCase = true)
                if (a11y != null && a11y.scrollScreen(down)) {
                    if (down) "Scrolled down" else "Scrolled up"
                } else {
                    "Scroll failed"
                }
            }
            "navigate" -> {
                if (a11y != null && a11y.navigate(decision.target)) {
                    "Navigated ${decision.target}"
                } else {
                    "Navigation failed"
                }
            }
            "download" -> {
                if (enqueueDownload(decision.url)) "Downloading" else "Download failed"
            }
            "stop_listening" -> "Paused"
            else -> null
        }
    }

    private fun launchApp(name: String): String? {
        if (name.isBlank()) return null
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(query, 0)
        val match = apps.firstOrNull {
            it.loadLabel(packageManager).toString().equals(name.trim(), ignoreCase = true)
        } ?: apps.firstOrNull {
            it.loadLabel(packageManager).toString().contains(name.trim(), ignoreCase = true)
        } ?: return null

        val label = match.loadLabel(packageManager).toString()
        val launch = packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return label
    }

    private fun enqueueDownload(url: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            addBotMessage(getString(R.string.download_failed, "not a valid http(s) URL"), "Download")
            return false
        }
        val fileName = url.substringAfterLast('/').substringBefore('?').ifBlank { "download" }
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setMimeType("application/octet-stream")
            setDescription(fileName)
            setTitle(fileName)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        return true
    }

    // ---------- TTS ----------

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post { setState(AssistantState.SPEAKING) }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            setState(AssistantState.IDLE)
                            if (continuousTalk) {
                                scheduleContinuousListen(350L)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            setState(AssistantState.IDLE)
                            if (continuousTalk) {
                                scheduleContinuousListen(500L)
                            }
                        }
                    }
                })
            }
        }
    }

    private fun speak(text: String) {
        if (!ttsReady || tts == null) {
            setState(AssistantState.IDLE)
            if (continuousTalk) scheduleContinuousListen(400L)
            return
        }
        setState(AssistantState.SPEAKING)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "skyvoice_${System.currentTimeMillis()}")
    }

    private fun scheduleContinuousListen(delayMs: Long) {
        continuousRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (continuousTalk && state == AssistantState.IDLE) {
                startListening()
            }
        }
        continuousRetryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    // ---------- Foreground & Notification ----------

    private fun ensureForeground() {
        val notif = buildNotification()
        if (!isForegroundStarted) {
            val hasMic = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val type = if (hasMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
                if (type != 0) {
                    startForeground(NOTIF_ID, notif, type)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
            } else {
                startForeground(NOTIF_ID, notif)
            }
            isForegroundStarted = true
        } else {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun updateNotification() {
        if (!isForegroundStarted) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val listenIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SkyVoiceService::class.java).setAction(ACTION_TOGGLE_LISTEN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val continuousIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, SkyVoiceService::class.java).setAction(ACTION_TOGGLE_CONTINUOUS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, SkyVoiceService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val statusText = when (state) {
            AssistantState.IDLE -> if (continuousTalk) "Continuous Talk Ready" else "Background Ready"
            AssistantState.LISTENING -> "Listening…"
            AssistantState.THINKING -> "Thinking…"
            AssistantState.SPEAKING -> "Speaking…"
        }

        val talkLabel = if (state == AssistantState.LISTENING) "Stop Mic" else "Talk"
        val contLabel = if (continuousTalk) "Loop: ON" else "Loop: OFF"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("SkyVoice v2")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, talkLabel, listenIntent)
            .addAction(0, contLabel, continuousIntent)
            .addAction(0, "Exit", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SkyVoice Background Assistant",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps SkyVoice ready for continuous voice commands in the background"
        }
        nm.createNotificationChannel(channel)
    }

    // ---------- Floating Capsule Overlay ----------

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showCapsule() {
        if (capsuleView != null || !Settings.canDrawOverlays(this)) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_capsule, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 48
            y = 220
        }

        val openBtn = view.findViewById<TextView>(R.id.capsuleOpenBtn)
        openBtn.setOnClickListener {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    wm.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleListen()
                    true
                }
                else -> false
            }
        }

        wm.addView(view, params)
        capsuleView = view
        capsuleParams = params
        updateCapsuleUi()
    }

    private fun removeCapsule() {
        val view = capsuleView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        capsuleView = null
        capsuleParams = null
    }

    private fun updateCapsuleUi() {
        val view = capsuleView ?: return
        val label = view.findViewById<TextView>(R.id.capsuleLabel)
        val dot = view.findViewById<View>(R.id.capsuleDot)

        val (text, colorRes) = when (state) {
            AssistantState.IDLE -> {
                val t = if (continuousTalk) "Loop Ready" else "SkyVoice"
                t to R.color.sv_accent
            }
            AssistantState.LISTENING -> "Listening…" to R.color.sv_danger
            AssistantState.THINKING -> "Thinking…" to R.color.sv_warning
            AssistantState.SPEAKING -> "Speaking…" to R.color.sv_primary
        }
        label.text = text
        val bg = dot.background as? GradientDrawable
        bg?.setColor(ContextCompat.getColor(this, colorRes))
    }

    // ---------- Helpers ----------

    private fun addUserMessage(text: String) {
        messages.add(ChatMessage(idGen.getAndIncrement(), isUser = true, text = text))
        notifyMessages()
    }

    private fun addBotMessage(text: String, badge: String? = null) {
        messages.add(ChatMessage(idGen.getAndIncrement(), isUser = false, text = text, badge = badge))
        notifyMessages()
    }

    private fun setState(newState: AssistantState) {
        state = newState
        notifyState()
        updateNotification()
        updateCapsuleUi()
    }

    private fun notifyState() {
        for (l in listeners) l.onStateChanged(state, partialText)
    }

    private fun notifyMessages() {
        val snapshot = messages.toList()
        for (l in listeners) l.onMessagesChanged(snapshot)
    }

    private fun notifySettings() {
        for (l in listeners) l.onSettingsChanged(continuousTalk, overlayEnabled)
    }

    private fun prefs() = getSharedPreferences("skyvoice_prefs", Context.MODE_PRIVATE)

    companion object {
        const val CHANNEL_ID = "skyvoice_bg"
        const val NOTIF_ID = 2001
        const val ACTION_TOGGLE_LISTEN = "com.mizomnz.skyvoice.TOGGLE_LISTEN"
        const val ACTION_TOGGLE_CONTINUOUS = "com.mizomnz.skyvoice.TOGGLE_CONTINUOUS"
        const val ACTION_SHOW_OVERLAY = "com.mizomnz.skyvoice.SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.mizomnz.skyvoice.HIDE_OVERLAY"
        const val ACTION_STOP_SERVICE = "com.mizomnz.skyvoice.STOP_SERVICE"
    }
}
