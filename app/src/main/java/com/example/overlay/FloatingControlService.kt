package com.example.overlay

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.example.R
import com.example.data.RecorderSettings
import com.example.data.SettingsRepository
import com.example.recording.ProjectionPermissionActivity
import com.example.recording.RecordingEngineController
import com.example.recording.RecordingPhase
import com.example.recording.RecordingSessionState
import com.example.recording.ScreenRecordingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Ultra-lightweight (<2MB RAM), 120Hz-ready native View floating control overlay.
 *
 * Key capabilities:
 * - Displays the Zero Recorder matte app logo + live monotonic MM:SS / HH:MM:SS timer strictly INSIDE the capsule
 * - Instant live Opacity (20%..100%) and proportional Logo/Widget Scaling (70%..140%, 38dp..64dp)
 * - In-widget Close/Minimize button smoothly docks into a slim 14dp×48dp screen-edge pull-tab without stopping recording
 * - Tap or inward swipe on the edge pull-tab immediately restores the floating widget
 * - Long-press (~250ms) + drag slides up a bottom-center circular "X" dismiss target with subtle haptics;
 *   releasing inside dismisses the widget for the current session ONLY (`isTemporarilyDismissed = true`)
 *   without modifying the persistent `floatingControlEnabled` DataStore preference
 */
class FloatingControlService : Service() {

    companion object {
        const val ACTION_SHOW = "com.example.overlay.SHOW"
        const val ACTION_HIDE = "com.example.overlay.HIDE"

        private const val LONG_PRESS_DISMISS_DELAY_MS = 250L

        private val COLOR_CAPSULE_BG = Color.parseColor("#FF121417")
        private val COLOR_CAPSULE_BORDER = Color.parseColor("#FF2A303A")
        private val COLOR_LOGO_BG = Color.parseColor("#FF121417")
        private val COLOR_CHIP_BG = Color.parseColor("#FF222730")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#FFF4F6F8")
        private val COLOR_DOT_REC = Color.parseColor("#FFE53935")
        private val COLOR_DOT_PAUSE = Color.parseColor("#FFF59E0B")
        private val COLOR_DOT_IDLE = Color.parseColor("#FF3B82F6")
        private val COLOR_STOP_BG = Color.parseColor("#FFD32F2F")
        private val COLOR_MIC_MUTED_BG = Color.parseColor("#FF5C1D24")
        private val COLOR_DISMISS_BG = Color.parseColor("#EE1C2026")
        private val COLOR_DISMISS_BORDER = Color.parseColor("#FF3B4352")
        private val COLOR_DISMISS_ACTIVE = Color.parseColor("#FFE53935")

        /**
         * Session-only dismissal flag set when user drags the widget into the bottom "X" zone.
         * Never disables persistent settings; automatically reset on next app launch or recording start.
         */
        @Volatile
        var isTemporarilyDismissed: Boolean = false

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            isTemporarilyDismissed = false
            context.startService(Intent(context, FloatingControlService::class.java).apply {
                action = ACTION_SHOW
            })
        }

        fun hide(context: Context) {
            context.startService(Intent(context, FloatingControlService::class.java).apply {
                action = ACTION_HIDE
            })
        }

        /**
         * Called on app launch or when starting a new screen recording:
         * resets any temporary session dismissal and restores the floating widget if enabled in settings.
         */
        fun restoreIfEnabled(context: Context, floatingSettingEnabled: Boolean) {
            isTemporarilyDismissed = false
            if (floatingSettingEnabled && Settings.canDrawOverlays(context)) {
                context.startService(Intent(context, FloatingControlService::class.java).apply {
                    action = ACTION_SHOW
                })
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val decelerateInterpolator = DecelerateInterpolator()

    private lateinit var windowManager: WindowManager
    private lateinit var settingsRepository: SettingsRepository

    // Primary floating overlay views
    private var rootFrame: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var capsuleContainer: LinearLayout? = null
    private var capsuleBg: GradientDrawable? = null
    private var handleGroup: LinearLayout? = null
    private var logoFrame: FrameLayout? = null
    private var logoBg: GradientDrawable? = null
    private var logoImageView: ImageView? = null
    private var timerBadge: LinearLayout? = null
    private var statusDotView: View? = null
    private var statusDotBg: GradientDrawable? = null
    private var timerTextView: TextView? = null
    private var controlsRow: LinearLayout? = null

    private var btnPrimary: TextView? = null
    private var btnStop: TextView? = null
    private var btnSnap: TextView? = null
    private var btnMic: TextView? = null
    private var btnDockEdge: TextView? = null

    // Slim screen-edge pull-tab (14dp × 48dp tucked flush against left/right border)
    private var edgeTabContainer: LinearLayout? = null
    private var edgeTabBg: GradientDrawable? = null
    private var edgeTabAccentDot: View? = null
    private var edgeTabAccentBg: GradientDrawable? = null
    private var edgeTabChevron: TextView? = null

    // Bottom-center circular "X" dismiss zone (attached only while long-press drag is active)
    private var dismissOverlayRoot: FrameLayout? = null
    private var dismissCircleView: TextView? = null
    private var dismissCircleBg: GradientDrawable? = null
    private var dismissLayoutParams: WindowManager.LayoutParams? = null
    private var isDismissTargetVisible = false
    private var isHoveringDismissZone = false
    private var isDismissAnimatingOut = false

    private var activeEdgeAnimator: ValueAnimator? = null
    private var longPressRunnable: Runnable? = null

    private var isExpanded = false
    private var isDockedToEdge = false
    private var dockedOnRightEdge = false
    private var latestSettings = RecorderSettings()
    private var latestSession = RecordingSessionState()

    // Cached layout state to prevent unnecessary WindowManager relayouts on 500ms timer ticks
    private var lastLayoutVisibility = -1
    private var lastLayoutExpanded = false
    private var lastDockedState = false
    private var lastScalePercent = -1
    private var lastTimerBadgeVisible = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsRepository = SettingsRepository(applicationContext)

        scope.launch {
            combine(
                settingsRepository.settingsFlow,
                RecordingEngineController.sessionState
            ) { settings, session -> settings to session }
                .collect { (settings, session) ->
                    latestSettings = settings
                    latestSession = session
                    updateOverlayUi(settings, session)
                }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                removeAllOverlayViews()
                RecordingEngineController.update { it.copy(floatingOverlayActive = false) }
                stopSelf()
            }
            else -> {
                if (!Settings.canDrawOverlays(this)) {
                    RecordingEngineController.update {
                        it.copy(
                            floatingOverlayActive = false,
                            statusBannerMessage = "Overlay permission required for floating game controls."
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                isTemporarilyDismissed = false
                isDismissAnimatingOut = false
                if (rootFrame == null) {
                    attachOverlayView()
                }
                if (isDockedToEdge) {
                    restoreFromEdgeTab(animate = false)
                }
                RecordingEngineController.update { it.copy(floatingOverlayActive = true) }
                updateOverlayUi(latestSettings, latestSession)
            }
        }
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachOverlayView() {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(220)
        }
        layoutParams = params

        val root = FrameLayout(this)

        // 1. Main Floating Capsule (App Logo + Live Timer inside + Expandable Controls)
        val capBg = GradientDrawable().apply {
            setColor(COLOR_CAPSULE_BG)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), COLOR_CAPSULE_BORDER)
        }
        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = capBg
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

        val handle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // App Logo Bubble (renders ic_launcher_foreground matte Z + crimson dot logo)
        val lBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_LOGO_BG)
            setStroke(dp(1.5f), COLOR_CAPSULE_BORDER)
        }
        val lFrame = FrameLayout(this).apply {
            background = lBg
            clipToOutline = true
        }
        val logoImg = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Zero Recorder Floating Controls"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        lFrame.addView(logoImg)

        // Live Timer strictly INSIDE the compact capsule beside the app logo
        val tBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_DOT_REC)
        }
        val dot = View(this).apply {
            background = dotDrawable
        }
        val timerView = TextView(this).apply {
            text = "00:00"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
        }
        tBadge.addView(dot)
        tBadge.addView(timerView)

        handle.addView(lFrame)
        handle.addView(tBadge)

        // Expanded Control Chips strictly INSIDE the same capsule
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        val primary = createActionChip("REC", COLOR_DOT_IDLE) {
            if (latestSession.isActiveOrPaused) {
                startService(ScreenRecordingService.controlIntent(this, ScreenRecordingService.ACTION_PAUSE_RESUME))
            } else {
                ProjectionPermissionActivity.launch(this, ProjectionPermissionActivity.MODE_RECORD)
            }
        }
        val stop = createActionChip("STOP", COLOR_STOP_BG) {
            startService(ScreenRecordingService.controlIntent(this, ScreenRecordingService.ACTION_STOP_RECORDING))
        }
        val snap = createActionChip("SHOT", COLOR_CHIP_BG) {
            if (latestSession.isActiveOrPaused) {
                startService(ScreenRecordingService.controlIntent(this, ScreenRecordingService.ACTION_TAKE_SCREENSHOT))
            } else {
                ProjectionPermissionActivity.launch(this, ProjectionPermissionActivity.MODE_SCREENSHOT)
            }
        }
        val mic = createActionChip("MIC", COLOR_CHIP_BG) {
            if (latestSession.isActiveOrPaused) {
                startService(ScreenRecordingService.controlIntent(this, ScreenRecordingService.ACTION_TOGGLE_MIC))
            } else {
                scope.launch {
                    settingsRepository.updateSettings { it.copy(micMuted = !it.micMuted) }
                }
            }
        }
        // In-widget Close / Minimize to Screen Edge button (never stops recording or destroys service)
        val dockEdgeBtn = createActionChip("✕", COLOR_CHIP_BG) {
            dockWidgetToNearestEdge()
        }.apply {
            contentDescription = "Hide floating widget to screen edge"
        }

        row.addView(primary)
        row.addView(stop)
        row.addView(snap)
        row.addView(mic)
        row.addView(dockEdgeBtn)

        capsule.addView(handle)
        capsule.addView(row)

        // 2. Slim Low-Profile Screen-Edge Pull-Tab (14dp × 48dp tucked flush against left/right edge)
        val eBg = GradientDrawable().apply {
            setColor(COLOR_CAPSULE_BG)
            setStroke(dp(1), COLOR_CAPSULE_BORDER)
        }
        val eDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_DOT_IDLE)
        }
        val eDot = View(this).apply {
            background = eDotBg
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(5)).apply {
                bottomMargin = dp(3)
            }
        }
        val eChevron = TextView(this).apply {
            text = "›"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
        }
        val eTab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = eBg
            visibility = View.GONE
            contentDescription = "Restore floating widget"
            layoutParams = FrameLayout.LayoutParams(dp(14), dp(48))
        }
        eTab.addView(eDot)
        eTab.addView(eChevron)

        root.addView(capsule)
        root.addView(eTab)

        // Attach lightweight drag + 250ms long-press bottom-dismiss touch handler on handle
        attachMainHandleTouchListener(handle, root, params)

        // Attach tap + inward-swipe restore handler on edge pull-tab
        attachEdgeTabTouchListener(eTab)

        rootFrame = root
        capsuleContainer = capsule
        capsuleBg = capBg
        handleGroup = handle
        logoFrame = lFrame
        logoBg = lBg
        logoImageView = logoImg
        timerBadge = tBadge
        statusDotView = dot
        statusDotBg = dotDrawable
        timerTextView = timerView
        controlsRow = row
        btnPrimary = primary
        btnStop = stop
        btnSnap = snap
        btnMic = mic
        btnDockEdge = dockEdgeBtn
        edgeTabContainer = eTab
        edgeTabBg = eBg
        edgeTabAccentDot = eDot
        edgeTabAccentBg = eDotBg
        edgeTabChevron = eChevron

        lastLayoutVisibility = -1
        lastLayoutExpanded = false
        lastDockedState = false
        lastScalePercent = -1
        lastTimerBadgeVisible = false

        runCatching { windowManager.addView(root, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachMainHandleTouchListener(
        handle: View,
        root: FrameLayout,
        params: WindowManager.LayoutParams
    ) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var moved = false
        var dismissDragMode = false
        val moveSlop = dp(6)
        val longPressSlop = dp(14)

        handle.setOnTouchListener { _, event ->
            if (isDismissAnimatingOut) return@setOnTouchListener true
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    activeEdgeAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    dismissDragMode = false
                    isHoveringDismissZone = false

                    // Schedule ~250ms long-press trigger to reveal bottom-center circular "X" dismiss zone
                    cancelPendingLongPress()
                    val runnable = Runnable {
                        dismissDragMode = true
                        performSubtleHaptic(14L)
                        showBottomDismissTarget()
                    }
                    longPressRunnable = runnable
                    mainHandler.postDelayed(runnable, LONG_PRESS_DISMISS_DELAY_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > moveSlop || abs(dy) > moveSlop) {
                        moved = true
                    }
                    // If user started dragging quickly before the 250ms hold completed, cancel long-press
                    if (!dismissDragMode && (abs(dx) > longPressSlop || abs(dy) > longPressSlop)) {
                        cancelPendingLongPress()
                    }

                    val screenW = resources.displayMetrics.widthPixels
                    val screenH = resources.displayMetrics.heightPixels
                    val maxX = (screenW - root.width).coerceAtLeast(0)
                    val maxY = (screenH - root.height).coerceAtLeast(0)
                    params.x = (initialX + dx).coerceIn(0, maxX)
                    params.y = (initialY + dy).coerceIn(dp(24), maxY)
                    runCatching { windowManager.updateViewLayout(root, params) }

                    if (dismissDragMode) {
                        val widgetCenterX = params.x + root.width / 2f
                        val widgetCenterY = params.y + root.height / 2f
                        val hovering = isPointInsideBottomDismissZone(widgetCenterX, widgetCenterY, screenW, screenH)
                        if (hovering != isHoveringDismissZone) {
                            isHoveringDismissZone = hovering
                            updateBottomDismissHoverVisual(hovering)
                            if (hovering) {
                                performSubtleHaptic(20L)
                            }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    cancelPendingLongPress()
                    if (dismissDragMode && isHoveringDismissZone) {
                        animateOutAndTemporarilyDismiss()
                    } else {
                        if (dismissDragMode) {
                            hideBottomDismissTarget()
                        }
                        if (!moved && !dismissDragMode) {
                            isExpanded = !isExpanded
                            updateOverlayUi(latestSettings, latestSession)
                        } else if (moved) {
                            snapCapsuleToNearestEdge()
                        }
                    }
                    dismissDragMode = false
                    isHoveringDismissZone = false
                    true
                }

                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEdgeTabTouchListener(edgeTab: View) {
        var downX = 0f
        var downY = 0f
        var triggeredRestore = false
        val swipeThreshold = dp(10)

        edgeTab.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    triggeredRestore = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!triggeredRestore) {
                        val dx = event.rawX - downX
                        val swipedInward = if (dockedOnRightEdge) dx < -swipeThreshold else dx > swipeThreshold
                        if (swipedInward) {
                            triggeredRestore = true
                            restoreFromEdgeTab(animate = true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!triggeredRestore) {
                        val dy = abs(event.rawY - downY)
                        if (dy < dp(24)) {
                            restoreFromEdgeTab(animate = true)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun dockWidgetToNearestEdge() {
        val root = rootFrame ?: return
        val params = layoutParams ?: return
        val screenW = resources.displayMetrics.widthPixels

        isExpanded = false
        dockedOnRightEdge = (params.x + root.width / 2) >= screenW / 2
        val targetX = if (dockedOnRightEdge) (screenW - dp(14)).coerceAtLeast(0) else 0

        activeEdgeAnimator?.cancel()
        val startX = params.x
        activeEdgeAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 175L
            interpolator = decelerateInterpolator
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(root, params) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    isDockedToEdge = true
                    params.x = if (dockedOnRightEdge) (screenW - dp(14)).coerceAtLeast(0) else 0
                    updateEdgeTabCornerShape()
                    updateOverlayUi(latestSettings, latestSession)
                }
            })
            start()
        }
    }

    private fun restoreFromEdgeTab(animate: Boolean) {
        val root = rootFrame ?: return
        val params = layoutParams ?: return
        val screenW = resources.displayMetrics.widthPixels

        isDockedToEdge = false
        isExpanded = false
        updateOverlayUi(latestSettings, latestSession)

        val estimatedWidth = (dp(latestSettings.floatingBubbleDiameterDp()) + dp(16))
            .coerceAtLeast(root.width)
        val targetX = if (dockedOnRightEdge) {
            (screenW - estimatedWidth - dp(10)).coerceAtLeast(dp(8))
        } else {
            dp(10)
        }

        if (!animate) {
            params.x = targetX
            runCatching { windowManager.updateViewLayout(root, params) }
            return
        }

        activeEdgeAnimator?.cancel()
        val startX = params.x
        activeEdgeAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 170L
            interpolator = decelerateInterpolator
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(root, params) }
            }
            start()
        }
    }

    private fun snapCapsuleToNearestEdge() {
        val root = rootFrame ?: return
        val params = layoutParams ?: return
        val screenW = resources.displayMetrics.widthPixels
        val snapRight = (params.x + root.width / 2) >= screenW / 2
        val targetX = if (snapRight) {
            (screenW - root.width - dp(8)).coerceAtLeast(dp(8))
        } else {
            dp(8)
        }

        activeEdgeAnimator?.cancel()
        val startX = params.x
        activeEdgeAnimator = ValueAnimator.ofInt(startX, targetX).apply {
            duration = 150L
            interpolator = decelerateInterpolator
            addUpdateListener { anim ->
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(root, params) }
            }
            start()
        }
    }

    private fun updateEdgeTabCornerShape() {
        val r = dp(10).toFloat()
        // Flush on the docked screen edge, smoothly rounded on the inward-facing side
        edgeTabBg?.cornerRadii = if (dockedOnRightEdge) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
        edgeTabChevron?.text = if (dockedOnRightEdge) "‹" else "›"
    }

    private fun showBottomDismissTarget() {
        if (isDismissTargetVisible) return
        ensureDismissOverlayAttached()
        val root = dismissOverlayRoot ?: return
        val circle = dismissCircleView ?: return

        isDismissTargetVisible = true
        root.visibility = View.VISIBLE
        circle.scaleX = 1f
        circle.scaleY = 1f
        circle.alpha = 0f
        circle.translationY = dp(84).toFloat()
        updateBottomDismissHoverVisual(false)

        circle.animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(180L)
            .setInterpolator(decelerateInterpolator)
            .start()
    }

    private fun hideBottomDismissTarget() {
        if (!isDismissTargetVisible) return
        isDismissTargetVisible = false
        val root = dismissOverlayRoot ?: return
        val circle = dismissCircleView ?: return

        circle.animate()
            .translationY(dp(84).toFloat())
            .alpha(0f)
            .setDuration(150L)
            .setInterpolator(decelerateInterpolator)
            .withEndAction {
                root.visibility = View.GONE
            }
            .start()
    }

    private fun updateBottomDismissHoverVisual(hovering: Boolean) {
        val circle = dismissCircleView ?: return
        dismissCircleBg?.setColor(if (hovering) COLOR_DISMISS_ACTIVE else COLOR_DISMISS_BG)
        dismissCircleBg?.setStroke(dp(1.5f), if (hovering) COLOR_TEXT_PRIMARY else COLOR_DISMISS_BORDER)
        val targetScale = if (hovering) 1.18f else 1.0f
        circle.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .setDuration(110L)
            .start()
    }

    private fun isPointInsideBottomDismissZone(
        widgetCenterX: Float,
        widgetCenterY: Float,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val targetCenterX = screenW / 2f
        val targetCenterY = screenH - dp(62).toFloat()
        val captureRadius = dp(76).toFloat()
        return hypot(widgetCenterX - targetCenterX, widgetCenterY - targetCenterY) <= captureRadius
    }

    /**
     * Animates the floating widget out into the bottom "X" zone and hides it ONLY for the
     * current session (`isTemporarilyDismissed = true`).
     * CRITICAL: Does NOT disable `floatingControlEnabled` in DataStore and does NOT stop recording!
     */
    private fun animateOutAndTemporarilyDismiss() {
        isDismissAnimatingOut = true
        isTemporarilyDismissed = true
        performSubtleHaptic(24L)

        val root = rootFrame
        if (root != null) {
            root.animate()
                .scaleX(0.35f)
                .scaleY(0.35f)
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(decelerateInterpolator)
                .withEndAction {
                    finishTemporarySessionDismiss()
                }
                .start()
        } else {
            finishTemporarySessionDismiss()
        }
        hideBottomDismissTarget()
    }

    private fun finishTemporarySessionDismiss() {
        removeAllOverlayViews()
        RecordingEngineController.update { it.copy(floatingOverlayActive = false) }
        stopSelf()
    }

    private fun ensureDismissOverlayAttached() {
        if (dismissOverlayRoot != null) return
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(32)
        }
        dismissLayoutParams = params

        val container = FrameLayout(this).apply {
            visibility = View.GONE
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_DISMISS_BG)
            setStroke(dp(1.5f), COLOR_DISMISS_BORDER)
        }
        val circle = TextView(this).apply {
            text = "✕"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = circleBg
            layoutParams = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.CENTER)
        }
        container.addView(circle)

        dismissOverlayRoot = container
        dismissCircleView = circle
        dismissCircleBg = circleBg

        runCatching { windowManager.addView(container, params) }
    }

    private fun createActionChip(label: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(16).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun applyProportionalScale(settings: RecorderSettings) {
        val bubblePx = dp(settings.floatingBubbleDiameterDp())
        val scale = settings.floatingScaleFactor()

        // Scale circular App Logo bubble (38dp..64dp)
        logoFrame?.layoutParams = LinearLayout.LayoutParams(bubblePx, bubblePx)

        // Scale capsule padding proportionally
        val padH = dp((4.5f * scale).coerceIn(3f, 8f))
        val padV = dp((4.5f * scale).coerceIn(3f, 8f))
        capsuleContainer?.setPadding(padH, padV, padH, padV)

        // Scale live timer dot & text proportionally without clipping or overflow
        val dotPx = dp((7.5f * scale).coerceIn(6f, 10f))
        statusDotView?.layoutParams = LinearLayout.LayoutParams(dotPx, dotPx).apply {
            marginEnd = dp((5f * scale).coerceIn(3.5f, 7f))
        }
        timerBadge?.setPadding(
            dp((7f * scale).coerceIn(5f, 11f)),
            0,
            dp((7f * scale).coerceIn(5f, 11f)),
            0
        )
        val timerSp = (12f * scale).coerceIn(10f, 15f)
        timerTextView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, timerSp)

        // Scale expanded control chips proportionally
        val chipSp = (10.5f * scale).coerceIn(9.5f, 13.5f)
        val chipPadH = dp((8.5f * scale).coerceIn(6f, 12f))
        val chipPadV = dp((5.5f * scale).coerceIn(4f, 9f))
        val chipMinW = dp((36f * scale).coerceIn(30f, 52f))
        val chipMinH = dp((32f * scale).coerceIn(26f, 44f))
        val chipGap = dp((4f * scale).coerceIn(3f, 6f))
        val chipRadius = dp((16f * scale).coerceIn(12f, 22f)).toFloat()

        listOfNotNull(btnPrimary, btnStop, btnSnap, btnMic, btnDockEdge).forEach { chip ->
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, chipSp)
            chip.minWidth = chipMinW
            chip.minHeight = chipMinH
            chip.setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
            (chip.background as? GradientDrawable)?.cornerRadius = chipRadius
            chip.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = chipGap
            }
        }
    }

    private fun updateOverlayUi(settings: RecorderSettings, session: RecordingSessionState) {
        val root = rootFrame ?: return
        if (isDismissAnimatingOut) return

        val shouldHide = settings.hideFloatingWhileRecording && session.isActiveOrPaused
        val targetVis = if (shouldHide) View.GONE else View.VISIBLE
        if (root.visibility != targetVis) {
            root.visibility = targetVis
        }

        // Apply Opacity (20%..100%) immediately to WindowManager view
        val targetAlpha = settings.floatingOpacity.coerceIn(0.20f, 1.0f)
        if (root.alpha != targetAlpha) {
            root.alpha = targetAlpha
        }

        // Apply dynamic Logo / Widget scaling (70%..140%) when changed
        val scalePct = settings.floatingLogoScalePercent.coerceIn(70, 140)
        if (scalePct != lastScalePercent) {
            applyProportionalScale(settings)
        }

        // Status ring & dot colors
        val accentColor = when (session.phase) {
            RecordingPhase.RECORDING -> COLOR_DOT_REC
            RecordingPhase.PAUSED -> COLOR_DOT_PAUSE
            else -> COLOR_CAPSULE_BORDER
        }
        logoBg?.setStroke(dp(1.5f), accentColor)
        statusDotBg?.setColor(
            when (session.phase) {
                RecordingPhase.RECORDING -> COLOR_DOT_REC
                RecordingPhase.PAUSED -> COLOR_DOT_PAUSE
                else -> COLOR_DOT_IDLE
            }
        )
        edgeTabAccentBg?.setColor(
            when (session.phase) {
                RecordingPhase.RECORDING -> COLOR_DOT_REC
                RecordingPhase.PAUSED -> COLOR_DOT_PAUSE
                else -> COLOR_DOT_IDLE
            }
        )

        // Toggle between slim Edge Pull-Tab and main Floating Capsule
        capsuleContainer?.visibility = if (isDockedToEdge) View.GONE else View.VISIBLE
        edgeTabContainer?.visibility = if (isDockedToEdge) View.VISIBLE else View.GONE

        // Live Timer strictly INSIDE the capsule beside the app logo
        val showTimerBadge = session.phase == RecordingPhase.RECORDING ||
            session.phase == RecordingPhase.PAUSED ||
            session.phase == RecordingPhase.COUNTDOWN
        timerBadge?.visibility = if (showTimerBadge) View.VISIBLE else View.GONE

        if (showTimerBadge) {
            val desiredTimerText = when (session.phase) {
                RecordingPhase.RECORDING -> if (settings.showRecordingTimer) session.formattedTimer else "REC"
                RecordingPhase.PAUSED -> session.formattedTimer
                RecordingPhase.COUNTDOWN -> "${session.countdownRemaining}s"
                else -> "00:00"
            }
            timerTextView?.let { tv ->
                if (tv.text != desiredTimerText) {
                    tv.text = desiredTimerText
                }
            }
        }

        val showRow = !isDockedToEdge && (isExpanded || !settings.floatingCompactMode)
        val rowVis = if (showRow) View.VISIBLE else View.GONE
        if (controlsRow?.visibility != rowVis) {
            controlsRow?.visibility = rowVis
        }

        val primaryText = when (session.phase) {
            RecordingPhase.RECORDING -> "PAUSE"
            RecordingPhase.PAUSED -> "RESUME"
            else -> "REC"
        }
        btnPrimary?.let { btn ->
            if (btn.text != primaryText) btn.text = primaryText
            (btn.background as? GradientDrawable)?.setColor(
                if (session.isActiveOrPaused) COLOR_CHIP_BG else COLOR_DOT_IDLE
            )
        }

        val stopVis = if (session.isActiveOrPaused) View.VISIBLE else View.GONE
        if (btnStop?.visibility != stopVis) {
            btnStop?.visibility = stopVis
        }

        val micMuted = if (session.isActiveOrPaused) session.micMuted else settings.micMuted
        val micLabel = if (micMuted) "MUTE" else "MIC"
        btnMic?.let { btn ->
            if (btn.text != micLabel) btn.text = micLabel
            (btn.background as? GradientDrawable)?.setColor(
                if (micMuted) COLOR_MIC_MUTED_BG else COLOR_CHIP_BG
            )
        }

        // Only update WindowManager layout when geometry/visibility actually changes (zero jank on 500ms timer ticks)
        val layoutChanged = targetVis != lastLayoutVisibility ||
            showRow != lastLayoutExpanded ||
            isDockedToEdge != lastDockedState ||
            scalePct != lastScalePercent ||
            showTimerBadge != lastTimerBadgeVisible

        if (layoutChanged) {
            lastLayoutVisibility = targetVis
            lastLayoutExpanded = showRow
            lastDockedState = isDockedToEdge
            lastScalePercent = scalePct
            lastTimerBadgeVisible = showTimerBadge
            layoutParams?.let { params ->
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun performSubtleHaptic(durationMs: Long) {
        if (!latestSettings.hapticFeedbackEnabled) return
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }

    private fun cancelPendingLongPress() {
        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun removeAllOverlayViews() {
        cancelPendingLongPress()
        activeEdgeAnimator?.cancel()
        activeEdgeAnimator = null

        rootFrame?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        dismissOverlayRoot?.let { view ->
            runCatching { windowManager.removeView(view) }
        }

        rootFrame = null
        capsuleContainer = null
        capsuleBg = null
        handleGroup = null
        logoFrame = null
        logoBg = null
        logoImageView = null
        timerBadge = null
        statusDotView = null
        statusDotBg = null
        timerTextView = null
        controlsRow = null
        edgeTabContainer = null
        edgeTabBg = null
        edgeTabAccentDot = null
        edgeTabAccentBg = null
        edgeTabChevron = null
        dismissOverlayRoot = null
        dismissCircleView = null
        dismissCircleBg = null
        isDismissTargetVisible = false
        isHoveringDismissZone = false
    }

    private fun dp(value: Int): Int = dp(value.toFloat())

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).roundToInt()

    override fun onDestroy() {
        removeAllOverlayViews()
        RecordingEngineController.update { it.copy(floatingOverlayActive = false) }
        scope.cancel()
        super.onDestroy()
    }
}
