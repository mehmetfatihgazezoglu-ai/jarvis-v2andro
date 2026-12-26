package com.jarvis.agent

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var setupProgressLabel: TextView
    private lateinit var setupProgressBar: ProgressBar

    private lateinit var accessibilityStatusDot: View
    private lateinit var accessibilityStatusLabel: TextView

    private lateinit var overlayStatusDot: View
    private lateinit var overlayStatusLabel: TextView

    private lateinit var captureStatusDot: View
    private lateinit var captureStatusLabel: TextView

    private lateinit var apiStatusDot: View
    private lateinit var apiStatusLabel: TextView

    private lateinit var apiKeyInput: EditText
    private lateinit var textCommandInput: EditText
    private lateinit var feedbackLabel: TextView
    private lateinit var hudSwitch: Switch

    private var updatingSwitchProgrammatically = false

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true || hasMicrophonePermission()
        if (micGranted) {
            requestScreenCaptureConsent()
        } else {
            showFeedback("Mikrofon izni sesli komutlar için gereklidir.")
        }
        refreshSetupStatus()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            showFeedback("Ekran yakalama servisi başlatıldı.")
        } else {
            showFeedback("Ekran yakalama izni reddedildi.")
        }
        refreshSetupStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildMonochromeSetupUi())
        apiKeyInput.setText(GeminiAgentClient.loadApiKey(this))
        refreshSetupStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshSetupStatus()
    }

    private fun buildMonochromeSetupUi(): View {
        val scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(26), dp(20), dp(36))
            setBackgroundColor(Color.BLACK)
        }

        val titleView = TextView(this).apply {
            text = "J.A.R.V.I.S."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
        }

        val subtitleView = TextView(this).apply {
            text = "Otonom Android Asistanı · Adım Adım Kurulum"
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(16))
        }

        root.addView(titleView)
        root.addView(subtitleView)

        // Kurulum İlerleme Kartı (0/4 -> 4/4)
        val progressCard = createCardContainer().apply {
            orientation = LinearLayout.VERTICAL
        }

        setupProgressLabel = TextView(this).apply {
            text = "Kurulum Durumu: 0 / 4"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
        }

        setupProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 4
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#27272A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply { topMargin = dp(10) }
        }

        progressCard.addView(setupProgressLabel)
        progressCard.addView(setupProgressBar)
        root.addView(progressCard)

        root.addView(createSectionHeader("Kurulum Adımları"))

        // Adım 1: Erişilebilirlik Servisi
        val (accCard, accDot, accLabel) = createPermissionRow(
            title = "1. Erişilebilirlik Servisi",
            description = "Ekranı okur ve dokunur. (Android 13+ gri ise: Uygulama Bilgileri > Kısıtlı ayarlara izin ver)",
            buttonText = "Ayarları Aç",
            onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        )
        accessibilityStatusDot = accDot
        accessibilityStatusLabel = accLabel
        root.addView(accCard)

        // Adım 2: Diğer Uygulamaların Üzerinde Gösterme
        val (ovlCard, ovlDot, ovlLabel) = createPermissionRow(
            title = "2. Üzerinde Gösterme (Şeffaf Mikro HUD)",
            description = "Küçük şeffaf HUD halkası, yazılı komut alanı ve acil durdurma katmanı.",
            buttonText = "İzin Ver",
            onClick = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        )
        overlayStatusDot = ovlDot
        overlayStatusLabel = ovlLabel
        root.addView(ovlCard)

        // Adım 3: Ekran Yakalama & Mikrofon
        val (capCard, capDot, capLabel) = createPermissionRow(
            title = "3. Ekran Yakalama ve Mikrofon",
            description = "MediaProjection ekran okuma ve tr-TR sesli komut girişi.",
            buttonText = "Başlat",
            onClick = { requestMicrophoneAndScreenCapture() }
        )
        captureStatusDot = capDot
        captureStatusLabel = capLabel
        root.addView(capCard)

        // Adım 4: Gemini API Anahtarı (Akıl Yürütme + Gemini 3.8 Flash Lite TTS)
        val apiCard = createCardContainer().apply {
            orientation = LinearLayout.VERTICAL
        }

        val apiTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        apiStatusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
        }

        val apiTitle = TextView(this).apply {
            text = "4. Gemini API Anahtarı"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        apiStatusLabel = TextView(this).apply {
            text = "Gerekli"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }

        apiTopRow.addView(apiStatusDot)
        apiTopRow.addView(apiTitle)
        apiTopRow.addView(apiStatusLabel)

        val apiHint = TextView(this).apply {
            text = "Hem ekran kontrolü hem de Gemini 3.8 Flash Lite TTS ses çıkışı için EncryptedSharedPreferences ile saklanır."
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(10))
        }

        apiKeyInput = EditText(this).apply {
            hint = "AIzaSy..."
            setHintTextColor(Color.parseColor("#52525B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#3F3F46"))
            }
        }

        val saveApiButton = Button(this).apply {
            text = "Anahtarı Şifreli Kaydet"
            isAllCaps = false
            setTextColor(Color.BLACK)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                val key = apiKeyInput.text?.toString()?.trim().orEmpty()
                if (key.isEmpty()) {
                    GeminiAgentClient.clearApiKey(this@MainActivity)
                    showFeedback("API anahtarı temizlendi.")
                } else {
                    GeminiAgentClient.saveApiKey(this@MainActivity, key)
                    showFeedback("API anahtarı şifreli olarak kaydedildi.")
                }
                refreshSetupStatus()
            }
        }

        apiCard.addView(apiTopRow)
        apiCard.addView(apiHint)
        apiCard.addView(apiKeyInput)
        apiCard.addView(saveApiButton)
        root.addView(apiCard)

        // Yüzen Mikro HUD Kontrolü
        root.addView(createSectionHeader("Mikro HUD ve Yazılı Komut"))

        val hudCard = createCardContainer().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val hudTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val hudTitle = TextView(this).apply {
            text = "Jarvis HUD'ı Başlat / Kapat"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        val hudDesc = TextView(this).apply {
            text = "Şeffaf küçük HUD; DUR basınca otomatik küçülür."
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(3), dp(12), 0)
        }

        hudTextCol.addView(hudTitle)
        hudTextCol.addView(hudDesc)

        hudSwitch = Switch(this).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (updatingSwitchProgrammatically) return@setOnCheckedChangeListener
                toggleFloatingHud(isChecked)
            }
        }

        hudCard.addView(hudTextCol)
        hudCard.addView(hudSwitch)
        root.addView(hudCard)

        // Yazılı Komut Kartı (Doğrudan uygulamadan yazılı komut gönderme)
        val commandCard = createCardContainer().apply {
            orientation = LinearLayout.VERTICAL
        }

        val cmdTitle = TextView(this).apply {
            text = "Yazılı Komut Gönder"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        val cmdHint = TextView(this).apply {
            text = "Mikrofon kullanmadan doğrudan yazılı görev verin (HUD üzerinden de \"Yaz\" ile gönderilebilir)."
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }

        textCommandInput = EditText(this).apply {
            hint = "Örn: WhatsApp'ı aç ve Ahmet'e yoldayım yaz"
            setHintTextColor(Color.parseColor("#52525B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#3F3F46"))
            }
        }

        val runTextCommandBtn = Button(this).apply {
            text = "Komutu Çalıştır"
            isAllCaps = false
            setTextColor(Color.BLACK)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener { sendWrittenCommandFromMain() }
        }

        commandCard.addView(cmdTitle)
        commandCard.addView(cmdHint)
        commandCard.addView(textCommandInput)
        commandCard.addView(runTextCommandBtn)
        root.addView(commandCard)

        feedbackLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#D4D4D8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(4), dp(10), dp(4), 0)
        }
        root.addView(feedbackLabel)

        scrollView.addView(root)
        return scrollView
    }

    private fun sendWrittenCommandFromMain() {
        val cmd = textCommandInput.text?.toString()?.trim().orEmpty()
        if (cmd.isEmpty()) {
            showFeedback("Lütfen bir komut yazın.")
            return
        }
        if (!FloatingHudService.isRunning()) {
            if (!canStartFloatingHud()) return
            val intent = Intent(this, FloatingHudService::class.java).apply {
                putExtra(FloatingHudService.EXTRA_PENDING_COMMAND, cmd)
            }
            ContextCompat.startForegroundService(this, intent)
            textCommandInput.setText("")
            resetSwitchState(true)
            moveTaskToBack(true)
            return
        }
        textCommandInput.setText("")
        moveTaskToBack(true)
        FloatingHudService.submitTextCommand(cmd)
    }

    private fun createSectionHeader(label: String): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, dp(14), 0, dp(8))
        }
    }

    private fun createCardContainer(): LinearLayout {
        return LinearLayout(this).apply {
            setPadding(dp(15), dp(13), dp(15), dp(13))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D0D0F"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#27272A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun createPermissionRow(
        title: String,
        description: String,
        buttonText: String,
        onClick: () -> Unit
    ): Triple<LinearLayout, View, TextView> {
        val card = createCardContainer().apply {
            orientation = LinearLayout.VERTICAL
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(8)
            }
        }

        val titleView = TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val statusView = TextView(this).apply {
            text = "Gerekli"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
        }

        topRow.addView(dot)
        topRow.addView(titleView)
        topRow.addView(statusView)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }

        val descView = TextView(this).apply {
            text = description
            setTextColor(Color.parseColor("#A1A1AA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
        }

        val actionButton = Button(this).apply {
            text = buttonText
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minHeight = 0
            minimumHeight = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#18181B"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#52525B"))
            }
            setOnClickListener { onClick() }
        }

        bottomRow.addView(descView)
        bottomRow.addView(actionButton)

        card.addView(topRow)
        card.addView(bottomRow)

        return Triple(card, dot, statusView)
    }

    private fun refreshSetupStatus() {
        val accActive = JarvisAccessibilityService.isRunning()
        val overlayActive = Settings.canDrawOverlays(this)
        val captureActive = hasMicrophonePermission() && ScreenCaptureService.isReady()
        val apiActive = GeminiAgentClient.loadApiKey(this).isNotEmpty()

        bindIndicator(accessibilityStatusDot, accessibilityStatusLabel, accActive)
        bindIndicator(overlayStatusDot, overlayStatusLabel, overlayActive)
        bindIndicator(captureStatusDot, captureStatusLabel, captureActive)
        bindIndicator(apiStatusDot, apiStatusLabel, apiActive)

        val completedSteps = listOf(accActive, overlayActive, captureActive, apiActive).count { it }
        setupProgressBar.progress = completedSteps
        setupProgressLabel.text = if (completedSteps == 4) {
            "Kurulum Tamamlandı (4 / 4) · Hazır"
        } else {
            "Kurulum Durumu: $completedSteps / 4"
        }

        updatingSwitchProgrammatically = true
        hudSwitch.isChecked = FloatingHudService.isRunning()
        updatingSwitchProgrammatically = false
    }

    private fun bindIndicator(dot: View, label: TextView, active: Boolean) {
        val color = if (active) Color.parseColor("#16A34A") else Color.parseColor("#DC2626")
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        label.text = if (active) "Aktif" else "Gerekli"
        label.setTextColor(color)
    }

    private fun requestMicrophoneAndScreenCapture() {
        val permissionsToAsk = mutableListOf<String>()
        if (!hasMicrophonePermission()) {
            permissionsToAsk.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionsToAsk.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (permissionsToAsk.isNotEmpty()) {
            runtimePermissionLauncher.launch(permissionsToAsk.toTypedArray())
        } else {
            requestScreenCaptureConsent()
        }
    }

    private fun requestScreenCaptureConsent() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun canStartFloatingHud(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            showFeedback("Önce 2. adımdaki Üzerinde Gösterme iznini verin.")
            resetSwitchState(false)
            return false
        }
        if (!JarvisAccessibilityService.isRunning()) {
            showFeedback("Önce 1. adımdaki Erişilebilirlik Servisini etkinleştirin.")
            resetSwitchState(false)
            return false
        }
        if (!ScreenCaptureService.isReady() || !hasMicrophonePermission()) {
            showFeedback("Önce 3. adımdaki Ekran Yakalama ve Mikrofon iznini başlatın.")
            resetSwitchState(false)
            return false
        }
        if (GeminiAgentClient.loadApiKey(this).isEmpty()) {
            showFeedback("Önce 4. adımda Gemini API anahtarınızı kaydedin.")
            resetSwitchState(false)
            return false
        }
        return true
    }

    private fun toggleFloatingHud(enable: Boolean) {
        if (enable) {
            if (!canStartFloatingHud()) return
            val intent = Intent(this, FloatingHudService::class.java)
            ContextCompat.startForegroundService(this, intent)
            showFeedback("Şeffaf mikro HUD başlatıldı. Çekirdeğe dokunarak sesli veya 'Yaz' ile yazılı komut verebilirsiniz.")
        } else {
            stopService(Intent(this, FloatingHudService::class.java))
            showFeedback("Jarvis HUD kapatıldı.")
        }
    }

    private fun resetSwitchState(checked: Boolean) {
        updatingSwitchProgrammatically = true
        hudSwitch.isChecked = checked
        updatingSwitchProgrammatically = false
    }

    private fun hasMicrophonePermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun showFeedback(message: String) {
        feedbackLabel.text = message
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
