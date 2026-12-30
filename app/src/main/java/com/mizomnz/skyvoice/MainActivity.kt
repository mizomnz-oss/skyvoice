package com.mizomnz.skyvoice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.mizomnz.skyvoice.databinding.ActivityMainBinding
import com.mizomnz.skyvoice.databinding.DialogSettingsBinding

class MainActivity : AppCompatActivity(), SkyVoiceService.Listener {

    private lateinit var binding: ActivityMainBinding
    private val adapter = ChatAdapter()

    private var service: SkyVoiceService? = null
    private var bound = false
    private var ignoreChipEvents = false

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startBackgroundService()
                service?.startListening()
            } else {
                Toast.makeText(this, R.string.need_mic, Toast.LENGTH_SHORT).show()
            }
        }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val overlayPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val granted = Settings.canDrawOverlays(this)
            if (granted) {
                startBackgroundService()
                service?.setOverlayCapsuleEnabled(true)
            } else {
                ignoreChipEvents = true
                binding.capsuleChip.isChecked = false
                ignoreChipEvents = false
            }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? SkyVoiceService.LocalBinder ?: return
            service = local.getService().also { it.addListener(this@MainActivity) }
            bound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecycler()
        setupControls()
        refreshHeaderAndBanner()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, SkyVoiceService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
        refreshHeaderAndBanner()
    }

    override fun onStop() {
        if (bound) {
            service?.removeListener(this)
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }

    private fun setupRecycler() {
        binding.chatRecycler.layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        binding.chatRecycler.adapter = adapter
    }

    private fun setupControls() {
        binding.micButton.setOnClickListener {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startBackgroundService()
                service?.toggleListen()
            } else {
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        binding.sendButton.setOnClickListener { submitTypedCommand() }

        binding.commandInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTypedCommand()
                true
            } else {
                false
            }
        }

        binding.stopButton.setOnClickListener {
            service?.stopAllAudio()
        }

        binding.settingsButton.setOnClickListener { showSettings() }
        binding.providerChip.setOnClickListener { showSettings() }
        binding.clearButton.setOnClickListener { service?.clearChat() }

        binding.bannerKeyBtn.setOnClickListener { showSettings() }
        binding.bannerA11yBtn.setOnClickListener { openAccessibilitySettings() }

        binding.continuousChip.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreChipEvents) return@setOnCheckedChangeListener
            if (isChecked) {
                val granted = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    ignoreChipEvents = true
                    binding.continuousChip.isChecked = false
                    ignoreChipEvents = false
                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    return@setOnCheckedChangeListener
                }
                startBackgroundService()
                service?.setContinuousTalkEnabled(true)
                if (service?.state == AssistantState.IDLE) {
                    service?.startListening()
                }
            } else {
                service?.setContinuousTalkEnabled(false)
            }
        }

        binding.capsuleChip.setOnCheckedChangeListener { _, isChecked ->
            if (ignoreChipEvents) return@setOnCheckedChangeListener
            if (isChecked) {
                if (Settings.canDrawOverlays(this)) {
                    startBackgroundService()
                    service?.setOverlayCapsuleEnabled(true)
                } else {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermission.launch(intent)
                }
            } else {
                service?.setOverlayCapsuleEnabled(false)
            }
        }
    }

    private fun submitTypedCommand() {
        val text = binding.commandInput.text.toString().trim()
        if (text.isEmpty()) return
        binding.commandInput.setText("")
        startBackgroundService()
        service?.sendTextCommand(text)
    }

    private fun startBackgroundService() {
        val intent = Intent(this, SkyVoiceService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    // ---------- SkyVoiceService.Listener ----------

    override fun onStateChanged(state: AssistantState, partialText: String) {
        val (label, dotColor, micText) = when (state) {
            AssistantState.IDLE -> Triple("Ready", R.color.sv_accent, "🎤")
            AssistantState.LISTENING -> Triple("Listening…", R.color.sv_danger, "⏹")
            AssistantState.THINKING -> Triple("Thinking…", R.color.sv_warning, "…")
            AssistantState.SPEAKING -> Triple("Speaking…", R.color.sv_primary, "⏹")
        }

        binding.statusLabel.text = label
        (binding.statusDot.background as? GradientDrawable)?.setColor(
            ContextCompat.getColor(this, dotColor)
        )
        binding.micButton.text = micText
        binding.micButton.isEnabled = state != AssistantState.THINKING
        binding.stopButton.visibility =
            if (state == AssistantState.IDLE) View.GONE else View.VISIBLE

        if (partialText.isNotBlank() && state == AssistantState.LISTENING) {
            binding.partialTranscript.visibility = View.VISIBLE
            binding.partialTranscript.text = "\"$partialText\""
        } else {
            binding.partialTranscript.visibility = View.GONE
        }
    }

    override fun onMessagesChanged(messages: List<ChatMessage>) {
        adapter.submitList(messages) {
            if (messages.isNotEmpty()) {
                binding.chatRecycler.scrollToPosition(messages.size - 1)
            }
        }
    }

    override fun onSettingsChanged(continuousTalk: Boolean, overlayEnabled: Boolean) {
        ignoreChipEvents = true
        binding.continuousChip.isChecked = continuousTalk
        binding.capsuleChip.isChecked = overlayEnabled && Settings.canDrawOverlays(this)
        ignoreChipEvents = false
    }

    // ---------- Settings & Permissions ----------

    private fun refreshHeaderAndBanner() {
        val prefs = getSharedPreferences("skyvoice_prefs", Context.MODE_PRIVATE)
        val settings = AiSettings.load(prefs)
        binding.providerChip.text = "${settings.provider.displayName} • ${settings.model}"

        val needsKey = settings.provider != AiProvider.CUSTOM && settings.apiKey.isBlank()
        val needsA11y = TypeAccessibilityService.instance == null

        binding.bannerKeyBtn.visibility = if (needsKey) View.VISIBLE else View.GONE
        binding.bannerA11yBtn.visibility = if (needsA11y) View.VISIBLE else View.GONE
        binding.setupBanner.visibility =
            if (needsKey || needsA11y) View.VISIBLE else View.GONE
    }

    private fun showSettings() {
        val prefs = getSharedPreferences("skyvoice_prefs", Context.MODE_PRIVATE)
        val dialogBinding = DialogSettingsBinding.inflate(layoutInflater)

        var selectedProvider = AiSettings.load(prefs).provider

        fun populateFields(provider: AiProvider) {
            val savedKey = prefs.getString("api_key_${provider.id}", "").orEmpty().ifBlank {
                if (provider == AiProvider.GEMINI) prefs.getString("api_key", "").orEmpty() else ""
            }
            val savedModel = prefs.getString("model_${provider.id}", "").orEmpty()
                .ifBlank { provider.defaultModel }
            val savedUrl = prefs.getString("base_url_${provider.id}", "").orEmpty()
                .ifBlank { provider.defaultBaseUrl }

            dialogBinding.apiKeyInput.setText(savedKey)
            dialogBinding.modelInput.setText(savedModel)
            dialogBinding.baseUrlInput.setText(savedUrl)
        }

        when (selectedProvider) {
            AiProvider.GEMINI -> dialogBinding.radioGemini.isChecked = true
            AiProvider.NVIDIA -> dialogBinding.radioNvidia.isChecked = true
            AiProvider.CUSTOM -> dialogBinding.radioCustom.isChecked = true
        }
        populateFields(selectedProvider)

        dialogBinding.providerGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedProvider = when (checkedId) {
                R.id.radioNvidia -> AiProvider.NVIDIA
                R.id.radioCustom -> AiProvider.CUSTOM
                else -> AiProvider.GEMINI
            }
            populateFields(selectedProvider)
        }

        dialogBinding.openA11yBtn.setOnClickListener { openAccessibilitySettings() }
        dialogBinding.openOverlayBtn.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermission.launch(intent)
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.settings_title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                val newSettings = AiSettings(
                    provider = selectedProvider,
                    apiKey = dialogBinding.apiKeyInput.text.toString().trim(),
                    model = dialogBinding.modelInput.text.toString().trim()
                        .ifBlank { selectedProvider.defaultModel },
                    baseUrl = dialogBinding.baseUrlInput.text.toString().trim()
                        .ifBlank { selectedProvider.defaultBaseUrl }
                )
                AiSettings.save(prefs, newSettings)
                refreshHeaderAndBanner()
                Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
}
