package com.assistant.screenagent

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var badgeAccessibility: TextView
    private lateinit var badgeOverlay: TextView
    private lateinit var badgeTts: TextView
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var etCommand: EditText
    private lateinit var etReaderText: EditText
    private lateinit var tvSpeedLabel: TextView
    private lateinit var seekSpeed: SeekBar
    private lateinit var cbAutoScroll: CheckBox
    private lateinit var rgLanguage: RadioGroup
    private lateinit var tvTtsStatus: TextView
    private lateinit var tvLog: TextView

    private var previewTts: ScreenReaderTts? = null
    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val voiceInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                etCommand.setText(spoken)
                Prefs.setLastCommand(this, spoken)
                appendLog("Voice captured: \"$spoken\"")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        restorePrefs()
        setupListeners()
        initLocalTtsCheck()
        attachServiceCallbacks()
        refreshStatusBadges()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusBadges()
        AgentAccessibilityService.instance?.getTtsAvailability()?.let { updateTtsBadge(it) }
    }

    override fun onDestroy() {
        AgentAccessibilityService.onLogListener = null
        AgentAccessibilityService.onServiceStateListener = null
        AgentAccessibilityService.onTtsAvailabilityListener = null
        previewTts?.shutdown()
        previewTts = null
        super.onDestroy()
    }

    private fun bindViews() {
        badgeAccessibility = findViewById(R.id.badge_accessibility)
        badgeOverlay = findViewById(R.id.badge_overlay)
        badgeTts = findViewById(R.id.badge_tts)
        etApiKey = findViewById(R.id.et_api_key)
        etModel = findViewById(R.id.et_model)
        etCommand = findViewById(R.id.et_command)
        etReaderText = findViewById(R.id.et_reader_text)
        tvSpeedLabel = findViewById(R.id.tv_speed_label)
        seekSpeed = findViewById(R.id.seek_speed)
        cbAutoScroll = findViewById(R.id.cb_auto_scroll)
        rgLanguage = findViewById(R.id.rg_language)
        tvTtsStatus = findViewById(R.id.tv_tts_status)
        tvLog = findViewById(R.id.tv_log)
    }

    private fun restorePrefs() {
        etApiKey.setText(Prefs.getApiKey(this))
        etModel.setText(Prefs.getModel(this))
        etCommand.setText(Prefs.getLastCommand(this))

        when (Prefs.getTtsLanguage(this)) {
            Prefs.LANG_URDU -> rgLanguage.check(R.id.rb_lang_ur)
            Prefs.LANG_ENGLISH -> rgLanguage.check(R.id.rb_lang_en)
            else -> rgLanguage.check(R.id.rb_lang_auto)
        }

        val rate = Prefs.getTtsRate(this)
        val progress = ((rate - 0.6f) * 10f).toInt().coerceIn(0, 12)
        seekSpeed.progress = progress
        tvSpeedLabel.text = String.format(Locale.US, "Speed: %.1fx", rate)
        cbAutoScroll.isChecked = Prefs.isAutoScrollEnabled(this)
    }

    private fun setupListeners() {
        findViewById<Button>(R.id.btn_open_accessibility).setOnClickListener {
            openSafeSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "Enable 'Jano AI' in Accessibility")
        }

        findViewById<Button>(R.id.btn_toggle_floating).setOnClickListener {
            handleFloatingButtonClick()
        }

        findViewById<Button>(R.id.btn_tts_settings).setOnClickListener {
            openTtsSettings()
        }

        findViewById<CheckBox>(R.id.cb_show_key).setOnCheckedChangeListener { _, checked ->
            val selection = etApiKey.selectionEnd
            etApiKey.inputType = if (checked) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            if (selection >= 0) etApiKey.setSelection(selection.coerceAtMost(etApiKey.text.length))
        }

        findViewById<TextView>(R.id.btn_model_flash).setOnClickListener {
            etModel.setText(Prefs.DEFAULT_MODEL)
        }

        findViewById<TextView>(R.id.btn_model_lite).setOnClickListener {
            etModel.setText(Prefs.FALLBACK_MODEL)
        }

        findViewById<Button>(R.id.btn_save_api).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            val model = etModel.text.toString().trim().ifEmpty { Prefs.DEFAULT_MODEL }
            Prefs.save(this, key, model)
            etModel.setText(model)
            appendLog("Saved settings (model: $model).")
            toast("Saved API Key & Model")
        }

        findViewById<Button>(R.id.btn_test_api).setOnClickListener {
            val key = etApiKey.text.toString().trim()
            val model = etModel.text.toString().trim().ifEmpty { Prefs.DEFAULT_MODEL }
            Prefs.save(this, key, model)
            appendLog("Testing Gemini API connection ($model)...")
            lifecycleScope.launch {
                val res = GeminiClient.testConnection(key, model)
                res.onSuccess { msg ->
                    appendLog("API test success: $msg")
                    toast("Gemini API connected!")
                }.onFailure { err ->
                    appendLog("API test failed: ${err.message}")
                    toast("API test failed")
                }
            }
        }

        findViewById<Button>(R.id.btn_voice).setOnClickListener {
            startVoiceInput()
        }

        findViewById<Button>(R.id.btn_start_agent).setOnClickListener {
            val cmd = etCommand.text.toString().trim()
            if (cmd.isEmpty()) {
                toast("Enter or speak a command first")
                return@setOnClickListener
            }
            Prefs.setLastCommand(this, cmd)
            val service = AgentAccessibilityService.instance
            if (service == null) {
                toast("Enable Jano AI in Accessibility Settings first")
                openSafeSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "Turn ON Jano AI")
                return@setOnClickListener
            }
            if (Prefs.getApiKey(this).isEmpty()) {
                val unsaved = etApiKey.text.toString().trim()
                if (unsaved.isNotEmpty()) {
                    Prefs.save(this, unsaved, etModel.text.toString().trim())
                } else {
                    toast("Please enter and save your Gemini API Key")
                    return@setOnClickListener
                }
            }
            service.startAgentTask(cmd)
        }

        findViewById<Button>(R.id.btn_stop_agent).setOnClickListener {
            AgentAccessibilityService.instance?.stopAll()
            previewTts?.stop()
            appendLog("Stopped agent & reading.")
        }

        findViewById<TextView>(R.id.chip_example_1).setOnClickListener {
            etCommand.setText("Open YouTube and search Surah Rahman")
        }

        findViewById<TextView>(R.id.chip_example_2).setOnClickListener {
            etCommand.setText("Open Settings and open Display")
        }

        rgLanguage.setOnCheckedChangeListener { _, checkedId ->
            val lang = when (checkedId) {
                R.id.rb_lang_ur -> Prefs.LANG_URDU
                R.id.rb_lang_en -> Prefs.LANG_ENGLISH
                else -> Prefs.LANG_AUTO
            }
            Prefs.setTtsLanguage(this, lang)
        }

        seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val rate = 0.6f + (progress * 0.1f)
                tvSpeedLabel.text = String.format(Locale.US, "Speed: %.1fx", rate)
                Prefs.setTtsRate(this@MainActivity, rate)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        cbAutoScroll.setOnCheckedChangeListener { _, isChecked ->
            Prefs.setAutoScrollEnabled(this, isChecked)
        }

        findViewById<Button>(R.id.btn_read_screen).setOnClickListener {
            val service = AgentAccessibilityService.instance
            if (service == null) {
                toast("Enable Jano AI in Accessibility first to read other apps")
                openSafeSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "Turn ON Jano AI")
                return@setOnClickListener
            }
            val lang = Prefs.getTtsLanguage(this)
            val autoScroll = cbAutoScroll.isChecked
            appendLog("Reading screen (lang=$lang, autoScroll=$autoScroll)...")
            service.readCurrentScreen(languageOverride = lang, autoScroll = autoScroll)
        }

        findViewById<Button>(R.id.btn_read_text).setOnClickListener {
            val text = etReaderText.text.toString().trim()
            if (text.isEmpty()) {
                toast("Paste or type text above to read aloud")
                return@setOnClickListener
            }
            val lang = Prefs.getTtsLanguage(this)
            val rate = Prefs.getTtsRate(this)
            val service = AgentAccessibilityService.instance
            if (service != null) {
                service.speakDirectText(text, lang)
            } else {
                previewTts?.speak(text, lang, rate)
            }
        }

        findViewById<Button>(R.id.btn_stop_read).setOnClickListener {
            AgentAccessibilityService.instance?.stopReading()
            previewTts?.stop()
        }

        findViewById<TextView>(R.id.btn_clear_log).setOnClickListener {
            logLines.clear()
            tvLog.text = "Log cleared."
        }
    }

    private fun handleFloatingButtonClick() {
        val service = AgentAccessibilityService.instance
        if (service != null) {
            val next = !service.isOverlayShowing()
            service.setOverlayVisible(next)
            refreshStatusBadges()
            toast(if (next) "Floating bar shown" else "Floating bar hidden")
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            try {
                startActivity(intent)
                toast("Allow 'Display over other apps'")
            } catch (_: Exception) {
                toast("Could not open overlay permission settings")
            }
        } else {
            toast("Turn ON Jano AI in Accessibility to show the floating bar")
            openSafeSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS, "Turn ON Jano AI")
        }
    }

    private fun startVoiceInput() {
        val langTag = when (Prefs.getTtsLanguage(this)) {
            Prefs.LANG_URDU -> "ur-PK"
            Prefs.LANG_ENGLISH -> "en-US"
            else -> Locale.getDefault().toLanguageTag()
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak a command (Urdu or English)")
        }
        try {
            voiceInputLauncher.launch(intent)
        } catch (_: Exception) {
            toast("No speech recognition app found on this device")
        }
    }

    private fun openTtsSettings() {
        val intent = Intent("com.android.settings.TTS_SETTINGS")
        try {
            startActivity(intent)
            toast("Download Urdu (Pakistan) voice data if missing")
        } catch (_: Exception) {
            openSafeSettings(Settings.ACTION_SETTINGS, "Open Settings -> Accessibility -> Text-to-speech")
        }
    }

    private fun openSafeSettings(action: String, message: String) {
        try {
            startActivity(Intent(action))
            toast(message)
        } catch (_: Exception) {
            toast("Could not open settings screen")
        }
    }

    private fun initLocalTtsCheck() {
        previewTts = ScreenReaderTts(
            context = this,
            onStatus = { status -> appendLog(status) },
            onAvailabilityChanged = { info -> updateTtsBadge(info) }
        )
    }

    private fun attachServiceCallbacks() {
        AgentAccessibilityService.onLogListener = { msg ->
            runOnUiThread { appendLog(msg) }
        }
        AgentAccessibilityService.onServiceStateListener = {
            runOnUiThread { refreshStatusBadges() }
        }
        AgentAccessibilityService.onTtsAvailabilityListener = { info ->
            runOnUiThread { updateTtsBadge(info) }
        }
    }

    private fun refreshStatusBadges() {
        val serviceOn = AgentAccessibilityService.instance != null
        badgeAccessibility.text = if (serviceOn) "Service: ON" else "Service: OFF"
        badgeAccessibility.setBackgroundResource(if (serviceOn) R.drawable.bg_badge_on else R.drawable.bg_badge_off)
        badgeAccessibility.setTextColor(
            ContextCompat.getColor(this, if (serviceOn) R.color.status_on_text else R.color.status_off_text)
        )

        val overlayOn = AgentAccessibilityService.instance?.isOverlayShowing() == true || Settings.canDrawOverlays(this)
        badgeOverlay.text = if (overlayOn) "Overlay: ON" else "Overlay: OFF"
        badgeOverlay.setBackgroundResource(if (overlayOn) R.drawable.bg_badge_on else R.drawable.bg_badge_off)
        badgeOverlay.setTextColor(
            ContextCompat.getColor(this, if (overlayOn) R.color.status_on_text else R.color.status_off_text)
        )
    }

    private fun updateTtsBadge(info: TtsAvailability) {
        tvTtsStatus.text = info.statusMessage
        val good = info.ready && info.urduAvailable
        badgeTts.text = when {
            !info.ready -> "TTS: OFF"
            info.urduAvailable -> "TTS: UR+EN"
            else -> "TTS: EN only"
        }
        badgeTts.setBackgroundResource(if (good) R.drawable.bg_badge_on else R.drawable.bg_badge_off)
        badgeTts.setTextColor(
            ContextCompat.getColor(this, if (good) R.color.status_on_text else R.color.status_off_text)
        )
    }

    private fun appendLog(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        logLines.addLast(line)
        while (logLines.size > 40) {
            logLines.removeFirst()
        }
        tvLog.text = logLines.joinToString("\n")
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
