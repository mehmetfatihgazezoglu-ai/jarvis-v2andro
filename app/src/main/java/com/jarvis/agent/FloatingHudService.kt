package com.jarvis.agent

import android.animation.ValueAnimator
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

class FloatingHudService : Service() {

    enum class HudState {
        IDLE,
        LISTENING,
        ANALYZING,
        ACTING
    }

    companion object {
        private const val CHANNEL_ID = "jarvis_floating_hud"
        private const val NOTIFICATION_ID = 1002
        const val EXTRA_PENDING_COMMAND = "com.jarvis.agent.EXTRA_PENDING_COMMAND"

        @Volatile
        var instance: FloatingHudService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun updateState(state: HudState, statusText: String) {
            instance?.applyHudState(state, statusText)
        }

        fun setMinimized(minimized: Boolean) {
            instance?.applyMinimizedState(minimized)
        }

        fun submitTextCommand(command: String) {
            instance?.handleTextCommand(command)
        }

        fun showTapFeedback(x: Float, y: Float) {
            instance?.triggerTapRipple(x, y)
        }

        suspend fun setOverlayTemporarilyHidden(hidden: Boolean) {
            val service = instance ?: return
            withContext(Dispatchers.Main.immediate) {
                val visibility = if (hidden) View.INVISIBLE else View.VISIBLE
                service.hudContainer?.visibility = visibility
                service.tapOverlayView?.visibility = visibility
                service.confirmContainer?.visibility =
                    if (hidden) View.INVISIBLE else service.confirmVisibilityBeforeHide
            }
        }

        suspend fun requestUserConfirmation(message: String): Boolean {
            val service = instance ?: return false
            return service.showConfirmationDialog(message)
        }

        fun dismissConfirmationIfShowing() {
            instance?.dismissConfirmation(approved = false)
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var voiceManager: VoiceManager
    private lateinit var agentClient: GeminiAgentClient

    private val mainHandler = Handler(Looper.getMainLooper())

    private var hudContainer: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var coreView: SkydiveReticleView? = null
    private var expandedStrip: LinearLayout? = null
    private var statusTextView: TextView? = null
    private var textInputRow: LinearLayout? = null
    private var commandEditText: EditText? = null

    private var isMinimized: Boolean = false
    private var isTextInputVisible: Boolean = false

    private var tapOverlayView: TapFeedbackOverlayView? = null
    private var confirmContainer: LinearLayout? = null
    private var confirmVisibilityBeforeHide: Int = View.GONE
    private var pendingConfirmation: CompletableDeferred<Boolean>? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startHudForeground()

        voiceManager = VoiceManager(
            context = this,
            onCommandRecognized = { command ->
                applyMinimizedState(false)
                agentClient.startGoal(command)
            },
            onListeningChanged = { listening ->
                if (listening) {
                    applyMinimizedState(false)
                    applyHudState(HudState.LISTENING, "Dinliyor")
                } else if (!agentClient.isTaskRunning()) {
                    applyHudState(HudState.IDLE, "Hazır")
                }
            },
            onErrorMessage = { error ->
                applyHudState(HudState.IDLE, error)
            }
        )

        agentClient = GeminiAgentClient(this, voiceManager)

        attachTapFeedbackLayer()
        attachSkydiveMicroHud()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pendingCommand = intent?.getStringExtra(EXTRA_PENDING_COMMAND)?.trim().orEmpty()
        if (pendingCommand.isNotEmpty()) {
            mainHandler.postDelayed({
                handleTextCommand(pendingCommand)
            }, 350L)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        dismissConfirmation(approved = false)
        agentClient.shutdown()
        voiceManager.release()
        removeViewsSafely()
        instance = null
        super.onDestroy()
    }

    private fun startHudForeground() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Mikro HUD")
            .setContentText("Şeffaf optik kontrol çekirdeği aktif.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun attachTapFeedbackLayer() {
        val overlay = TapFeedbackOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        tapOverlayView = overlay
        windowManager.addView(overlay, params)
    }

    /**
     * Skydive vizör tarzında küçük, ultra şeffaf mikro HUD:
     * - Küçültülmüş halde: yalnızca 34dp şeffaf optik nişangah halkası
     * - Genişletilmiş halde: optik halka + kısa durum + yazılı komut ("Yaz") + tek dokunuş "DUR"
     * - DURDUR basıldığında tüm işlemler iptal olur ve HUD otomatik küçülür.
     */
    private fun attachSkydiveMicroHud() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(4), dp(6), dp(4))
            background = buildTransparentGlassBackground(radiusDp = 18)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val core = SkydiveReticleView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            contentDescription = "J.A.R.V.I.S. Optik Çekirdek"
        }

        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
        }

        val statusText = TextView(this).apply {
            text = "Hazır"
            setTextColor(Color.parseColor("#E4FFFFFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            maxWidth = dp(112)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
        }

        val typeToggleBtn = Button(this).apply {
            text = "Yaz"
            isAllCaps = false
            setTextColor(Color.parseColor("#F4F4F5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#5918181B"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(5)
            }
            setOnClickListener {
                toggleTextInputBar(!isTextInputVisible)
            }
        }

        val stopButton = Button(this).apply {
            text = "DUR"
            isAllCaps = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CCDC2626"))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener {
                toggleTextInputBar(false)
                voiceManager.stopListening()
                agentClient.emergencyStop(silent = false, minimizeHud = true)
            }
        }

        strip.addView(statusText)
        strip.addView(typeToggleBtn)
        strip.addView(stopButton)

        topRow.addView(core)
        topRow.addView(strip)

        // Yazılı komut giriş satırı (açıldığında klavye odağı alır, gönderince kapanır)
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }

        val inputField = EditText(this).apply {
            hint = "Komut yazın..."
            setHintTextColor(Color.parseColor("#99A1A1AA"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            singleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#99000000"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(168), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitFromFloatingInput()
                    true
                } else {
                    false
                }
            }
        }

        val sendTextBtn = Button(this).apply {
            text = "Gönder"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6FFFFFF"))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { submitFromFloatingInput() }
        }

        inputRow.addView(inputField)
        inputRow.addView(sendTextBtn)

        root.addView(topRow)
        root.addView(inputRow)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(96)
        }

        setupDragAndTapTouchListener(core, params, root)

        hudContainer = root
        hudParams = params
        coreView = core
        expandedStrip = strip
        statusTextView = statusText
        textInputRow = inputRow
        commandEditText = inputField

        windowManager.addView(root, params)
    }

    private fun buildTransparentGlassBackground(radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor("#6609090B")) // Ultra şeffaf ~40% koyu cam
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor("#3BFFFFFF"))
        }
    }

    private fun submitFromFloatingInput() {
        val text = commandEditText?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            toggleTextInputBar(false)
            return
        }
        commandEditText?.setText("")
        toggleTextInputBar(false)
        handleTextCommand(text)
    }

    private fun handleTextCommand(command: String) {
        mainHandler.post {
            val cleaned = command.trim()
            if (cleaned.isEmpty()) return@post
            agentClient.startGoal(cleaned)
        }
    }

    private fun toggleTextInputBar(show: Boolean) {
        mainHandler.post {
            isTextInputVisible = show
            if (show && isMinimized) {
                isMinimized = false
                expandedStrip?.visibility = View.VISIBLE
            }
            textInputRow?.visibility = if (show) View.VISIBLE else View.GONE

            val params = hudParams ?: return@post
            val container = hudContainer ?: return@post

            params.flags = if (show) {
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            windowManager.updateViewLayout(container, params)

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (show) {
                commandEditText?.requestFocus()
                commandEditText?.postDelayed({
                    commandEditText?.let { imm.showSoftInput(it, InputMethodManager.SHOW_IMPLICIT) }
                }, 80L)
            } else {
                commandEditText?.windowToken?.let { token ->
                    imm.hideSoftInputFromWindow(token, 0)
                }
            }
        }
    }

    private fun applyMinimizedState(minimized: Boolean) {
        mainHandler.post {
            isMinimized = minimized
            if (minimized) {
                isTextInputVisible = false
                textInputRow?.visibility = View.GONE
                expandedStrip?.visibility = View.GONE
                hudContainer?.setPadding(dp(3), dp(3), dp(3), dp(3))
                hudContainer?.background = buildTransparentGlassBackground(radiusDp = 24)
                val params = hudParams
                val container = hudContainer
                if (params != null && container != null) {
                    params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    windowManager.updateViewLayout(container, params)
                }
            } else {
                expandedStrip?.visibility = View.VISIBLE
                hudContainer?.setPadding(dp(5), dp(4), dp(6), dp(4))
                hudContainer?.background = buildTransparentGlassBackground(radiusDp = 18)
            }
        }
    }

    private fun setupDragAndTapTouchListener(
        dragHandle: View,
        params: WindowManager.LayoutParams,
        container: View
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        dragHandle.setOnTouchListener { _, event ->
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
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(container, params)
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (isMinimized) {
                            applyMinimizedState(false)
                        } else if (agentClient.isTaskRunning()) {
                            agentClient.emergencyStop(silent = false, minimizeHud = true)
                        } else {
                            voiceManager.startListening()
                        }
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun applyHudState(state: HudState, statusText: String) {
        mainHandler.post {
            coreView?.setState(state)
            statusTextView?.text = statusText
        }
    }

    private fun triggerTapRipple(x: Float, y: Float) {
        mainHandler.post {
            tapOverlayView?.triggerRipple(x, y)
        }
    }

    private suspend fun showConfirmationDialog(message: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingConfirmation = deferred

        withContext(Dispatchers.Main.immediate) {
            removeConfirmView()

            val dialogCard = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#E609090B"))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.WHITE)
                }
            }

            val titleView = TextView(this@FloatingHudService).apply {
                text = "Kritik İşlem Onayı"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }

            val bodyView = TextView(this@FloatingHudService).apply {
                text = message
                setTextColor(Color.parseColor("#D4D4D8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(0, dp(8), 0, dp(16))
            }

            val buttonRow = LinearLayout(this@FloatingHudService).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val cancelBtn = Button(this@FloatingHudService).apply {
                text = "İptal"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#18181B"))
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(1), Color.parseColor("#52525B"))
                }
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener { dismissConfirmation(approved = false) }
            }

            val approveBtn = Button(this@FloatingHudService).apply {
                text = "Onayla"
                isAllCaps = false
                setTextColor(Color.BLACK)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                background = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(6).toFloat()
                }
                setPadding(dp(18), dp(8), dp(18), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
                setOnClickListener { dismissConfirmation(approved = true) }
            }

            buttonRow.addView(cancelBtn)
            buttonRow.addView(approveBtn)

            dialogCard.addView(titleView)
            dialogCard.addView(bodyView)
            dialogCard.addView(buttonRow)

            val params = WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                PixelFormat.TRANSLUCENT
            ).apply {
                dimAmount = 0.55f
                gravity = Gravity.CENTER
            }

            confirmContainer = dialogCard
            confirmVisibilityBeforeHide = View.VISIBLE
            windowManager.addView(dialogCard, params)
        }

        return deferred.await()
    }

    private fun dismissConfirmation(approved: Boolean) {
        mainHandler.post {
            removeConfirmView()
            pendingConfirmation?.complete(approved)
            pendingConfirmation = null
        }
    }

    private fun removeConfirmView() {
        confirmContainer?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        confirmContainer = null
        confirmVisibilityBeforeHide = View.GONE
    }

    private fun removeViewsSafely() {
        removeConfirmView()
        hudContainer?.let { runCatching { windowManager.removeView(it) } }
        tapOverlayView?.let { runCatching { windowManager.removeView(it) } }
        hudContainer = null
        tapOverlayView = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "J.A.R.V.I.S. Mikro HUD",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    /**
     * Skydive optik vizör tarzında küçük şeffaf nişangah çekirdeği.
     */
    private class SkydiveReticleView(context: Context) : View(context) {
        private var currentState: HudState = HudState.IDLE
        private var sweepAngleOffset = 0f
        private var pulseAlpha = 230

        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            strokeCap = Paint.Cap.ROUND
        }

        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            color = Color.parseColor("#80FFFFFF")
        }

        private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val arcBounds = RectF()

        private val rotationAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                sweepAngleOffset = it.animatedValue as Float
                pulseAlpha = if (currentState == HudState.ACTING) {
                    val wave = kotlin.math.sin(Math.toRadians(sweepAngleOffset.toDouble() * 4))
                    (135 + (100 * wave)).toInt().coerceIn(70, 235)
                } else {
                    230
                }
                invalidate()
            }
            start()
        }

        fun setState(state: HudState) {
            currentState = state
            rotationAnimator.duration = when (state) {
                HudState.IDLE -> 3400L
                HudState.LISTENING -> 1400L
                HudState.ANALYZING -> 1000L
                HudState.ACTING -> 850L
            }
            invalidate()
        }

        override fun onDetachedFromWindow() {
            rotationAnimator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val radius = (minOf(width, height) / 2f) - 4f

            val activeColor = when (currentState) {
                HudState.IDLE -> Color.parseColor("#38BDF8")       // Sakin mavi
                HudState.LISTENING -> Color.parseColor("#2DD4BF")  // Parlak turkuaz
                HudState.ANALYZING -> Color.parseColor("#A855F7")  // Mor
                HudState.ACTING -> Color.parseColor("#22D3EE")     // Camgöbeği
            }

            // Skydive altimetre tarzı 4 yön mikro optik çentik
            val tickLen = 4.5f
            canvas.drawLine(cx, cy - radius, cx, cy - radius + tickLen, tickPaint)
            canvas.drawLine(cx, cy + radius - tickLen, cx, cy + radius, tickPaint)
            canvas.drawLine(cx - radius, cy, cx - radius + tickLen, cy, tickPaint)
            canvas.drawLine(cx + radius - tickLen, cy, cx + radius, cy, tickPaint)

            arcPaint.color = activeColor
            arcPaint.alpha = pulseAlpha
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(arcBounds, sweepAngleOffset, 95f, false, arcPaint)
            canvas.drawArc(arcBounds, sweepAngleOffset + 180f, 95f, false, arcPaint)

            centerDotPaint.color = activeColor
            centerDotPaint.alpha = pulseAlpha
            canvas.drawCircle(cx, cy, radius * 0.24f, centerDotPaint)
        }
    }

    /**
     * 0.5 saniyelik neon mavi dokunma halkası görsel geri bildirim katmanı.
     */
    private class TapFeedbackOverlayView(context: Context) : View(context) {
        private var tapX = -1f
        private var tapY = -1f
        private var progress = 1f
        private var animator: ValueAnimator? = null

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 7f
            color = Color.parseColor("#38BDF8")
        }

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38BDF8")
        }

        fun triggerRipple(x: Float, y: Float) {
            tapX = x
            tapY = y
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 500L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (tapX < 0f || tapY < 0f || progress >= 1f) return

            val alpha = ((1f - progress) * 255).toInt().coerceIn(0, 255)
            val radius = 16f + (progress * 70f)

            ringPaint.alpha = alpha
            dotPaint.alpha = (alpha * 0.45f).toInt()

            canvas.drawCircle(tapX, tapY, radius, ringPaint)
            canvas.drawCircle(tapX, tapY, 10f * (1f - progress * 0.5f), dotPaint)
        }
    }
}
