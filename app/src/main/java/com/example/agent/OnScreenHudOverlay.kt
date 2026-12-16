package com.example.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Minimal, freely draggable Floating Cross Ball (`✖`) overlay for Task Mode.
 *
 * - Replaces the wide top HUD bar so AI & user get ~100% unobstructed full-screen visibility.
 * - Can be dragged anywhere on screen or tossed/flicked smoothly across edges ("utha ke rakh ya fek sake").
 * - Single user tap on `✖` immediately triggers the exact normal hard-stop (`ACTION_HARD_KILL`).
 * - Protected two ways against AI self-clicks:
 *   1) Entirely detached from WindowManager during AI screenshots and AI touch/scroll gestures.
 *   2) Rejects taps inside [TapMindAccessibilityService.isSyntheticAiTouchWindowActive].
 */
class OnScreenHudOverlay(
    private val context: Context,
    private val useApplicationOverlay: Boolean = false
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: FrameLayout? = null
    private var ballButton: TextView? = null
    private var ballBackgroundDrawable: GradientDrawable? = null

    private var isAttached = false

    @Volatile
    private var shouldStayVisible = false

    @Volatile
    private var userClosedLatch = false

    @Volatile
    private var temporaryHideDepth = 0
    private val isTemporarilyHidden: Boolean
        get() = temporaryHideDepth > 0

    @Volatile
    private var currentIsPaused: Boolean = false

    @Volatile
    private var latestIsListeningMic: Boolean = false

    private var lastRingColor: Int = 0
    private var windowLayoutParams: WindowManager.LayoutParams? = null
    private var activeFlingAnimator: ValueAnimator? = null
    private var pendingShowRunnable: Runnable? = null

    // Saved coordinates persist across temporary detaches & sessions
    private var savedBallX: Int? = null
    private var savedBallY: Int? = null

    init {
        registerInstance(this)
        loadSavedBallPosition()
    }

    fun allowShowAfterNewUserStart() {
        userClosedLatch = false
    }

    /**
     * Temporarily detaches this floating ball overlay from WindowManager (`removeViewImmediate`)
     * during AI physical touch dispatch or screenshot capture so the AI always sees the complete
     * clean screen and never taps the ball itself.
     */
    fun setTemporarilyHiddenForClick(hidden: Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return applyTemporaryHiddenStateOnMain(hidden)
        }
        var detachedNow = false
        val latch = java.util.concurrent.CountDownLatch(1)
        mainHandler.post {
            try {
                detachedNow = applyTemporaryHiddenStateOnMain(hidden)
            } finally {
                latch.countDown()
            }
        }
        runCatching {
            latch.await(260L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        return detachedNow
    }

    private fun disposeContainerViews() {
        activeFlingAnimator?.cancel()
        activeFlingAnimator = null
        rootContainer = null
        ballButton = null
        ballBackgroundDrawable = null
        lastRingColor = 0
    }

    private fun detachContainerSafely(container: FrameLayout?): Boolean {
        val wasAttached = isAttached || (container != null && (container.isAttachedToWindow || container.parent != null))
        isAttached = false
        activeFlingAnimator?.cancel()
        activeFlingAnimator = null
        if (container != null) {
            container.visibility = View.GONE
            if (container.isAttachedToWindow || container.parent != null) {
                runCatching { windowManager.removeViewImmediate(container) }
            }
        }
        disposeContainerViews()
        return wasAttached
    }

    private fun applyTemporaryHiddenStateOnMain(hidden: Boolean): Boolean {
        return try {
            if (hidden) {
                temporaryHideDepth++
                detachContainerSafely(rootContainer)
            } else {
                temporaryHideDepth = (temporaryHideDepth - 1).coerceAtLeast(0)
                if (temporaryHideDepth == 0 && shouldStayVisible && !userClosedLatch && !isAttached) {
                    ensureViewCreated()
                    applyCachedStateToViews()
                    rootContainer?.let { attachOverlayToWindowManager(it) }
                }
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to toggle temporary floating ball attachment: ${e.message}")
            false
        }
    }

    private fun resolveStatusBarTopOffsetPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (resId > 0) {
            runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(0)
        } else {
            0
        }
        val minOffsetPx = dpToPx(36f).toInt()
        return maxOf(statusBarPx + dpToPx(8f).toInt(), minOffsetPx)
    }

    private fun screenDimensionsPx(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
    }

    private fun ballContainerSizePx(): Int {
        // 54dp orb + 4dp padding each side = 62dp total window footprint
        return dpToPx(62f).roundToInt()
    }

    private fun computePositionLimits(): BallBounds {
        val (screenW, screenH) = screenDimensionsPx()
        val windowSize = ballContainerSizePx()
        val edgePad = dpToPx(4f).roundToInt()
        val minX = edgePad
        val maxX = (screenW - windowSize - edgePad).coerceAtLeast(minX)
        val minY = resolveStatusBarTopOffsetPx()
        val maxY = (screenH - windowSize - dpToPx(24f).roundToInt()).coerceAtLeast(minY)
        return BallBounds(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
    }

    private fun loadSavedBallPosition() {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_BALL_X) && prefs.contains(KEY_BALL_Y)) {
                savedBallX = prefs.getInt(KEY_BALL_X, 0)
                savedBallY = prefs.getInt(KEY_BALL_Y, 0)
            }
        }
    }

    private fun persistBallPosition(x: Int, y: Int) {
        savedBallX = x
        savedBallY = y
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_BALL_X, x)
                .putInt(KEY_BALL_Y, y)
                .apply()
        }
    }

    private fun resolveInitialOrSavedPosition(): Pair<Int, Int> {
        val bounds = computePositionLimits()
        val rawX = savedBallX ?: bounds.maxX
        val rawY = savedBallY ?: (bounds.minY + dpToPx(56f).roundToInt()).coerceAtMost(bounds.maxY)
        return clampBallCoordinates(rawX, rawY, bounds)
    }

    private fun attachOverlayToWindowManager(container: FrameLayout) {
        if (isAttached) return
        if (container.parent != null || container.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(container) }
        }
        container.visibility = View.VISIBLE
        val (initX, initY) = resolveInitialOrSavedPosition()
        val overlayType = if (useApplicationOverlay) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        } else {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        val params = windowLayoutParams ?: WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initX
            y = initY
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }.also { windowLayoutParams = it }

        params.gravity = Gravity.TOP or Gravity.START
        params.x = initX
        params.y = initY
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        windowManager.addView(container, params)
        isAttached = true
    }

    private fun applyCachedStateToViews() {
        val ringColor = when {
            latestIsListeningMic -> Color.parseColor("#10B981")
            currentIsPaused -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#F43F5E")
        }
        if (ringColor != lastRingColor || ballBackgroundDrawable == null) {
            lastRingColor = ringColor
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EB0B132B"))
                setStroke(dpToPx(2.4f).roundToInt(), ringColor)
            }
            ballBackgroundDrawable = bg
            ballButton?.background = bg
        }
        ballButton?.text = "✕"
    }

    fun showOrUpdate(
        @Suppress("UNUSED_PARAMETER") badge: String,
        @Suppress("UNUSED_PARAMETER") statusText: String,
        isPaused: Boolean,
        isListeningMic: Boolean,
        @Suppress("UNUSED_PARAMETER") suggestedNextTasks: List<String> = emptyList(),
        @Suppress("UNUSED_PARAMETER") alternativeProposalLabel: String? = null,
        @Suppress("UNUSED_PARAMETER") onAcceptAlternative: (() -> Unit)? = null,
        @Suppress("UNUSED_PARAMETER") onRefuseAndRetrySame: (() -> Unit)? = null
    ) {
        if (userClosedLatch) {
            return
        }
        val runnable = Runnable {
            try {
                if (userClosedLatch) return@Runnable
                currentIsPaused = isPaused
                latestIsListeningMic = isListeningMic
                shouldStayVisible = true

                if (isTemporarilyHidden) {
                    return@Runnable
                }

                ensureViewCreated()
                val container = rootContainer ?: return@Runnable
                applyCachedStateToViews()

                if (!isAttached) {
                    attachOverlayToWindowManager(container)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to show/update floating cross ball: ${e.message}")
            }
        }
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = runnable
        mainHandler.post(runnable)
    }

    fun hide(explicitUserClose: Boolean = false) {
        if (explicitUserClose) {
            userClosedLatch = true
        }
        shouldStayVisible = false
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = null

        val detachAction = Runnable {
            try {
                shouldStayVisible = false
                temporaryHideDepth = 0
                detachContainerSafely(rootContainer)
            } catch (e: Exception) {
                isAttached = false
                disposeContainerViews()
                Log.w(TAG, "Failed to hide floating cross ball: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachAction.run()
        } else {
            mainHandler.post(detachAction)
        }
    }

    private fun ensureViewCreated() {
        if (rootContainer != null) return

        val padPx = dpToPx(4f).roundToInt()
        val wrapper = FrameLayout(context).apply {
            setPadding(padPx, padPx, padPx, padPx)
            clipChildren = false
            clipToPadding = false
        }

        val orbSizePx = dpToPx(54f).roundToInt()
        val orb = TextView(context).apply {
            text = "✕"
            contentDescription = "Stop Task Mode Agent"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            elevation = dpToPx(10f)
            isClickable = true
            isFocusable = false
            isEnabled = true
            layoutParams = FrameLayout.LayoutParams(orbSizePx, orbSizePx)
        }

        bindDraggableStopBallBehavior(wrapper, orb)
        wrapper.addView(orb)
        ballButton = orb
        rootContainer = wrapper
    }

    private fun bindDraggableStopBallBehavior(container: FrameLayout, orb: TextView) {
        val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.coerceAtLeast(10)
        var initialWindowX = 0
        var initialWindowY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var velocityTracker: VelocityTracker? = null
        var lastStopTriggerUptime = 0L

        fun triggerStopAgentNow() {
            // Double lock: never stop if triggered during AI synthetic gesture / hidden capture window!
            if (isTemporarilyHidden || TapMindAccessibilityService.isSyntheticAiTouchWindowActive()) {
                return
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastStopTriggerUptime < 350L) return
            lastStopTriggerUptime = now

            hide(explicitUserClose = true)
            TapMindAgentService.markHardKilledByUser(context)
            TapMindAgentService.triggerHudActionImmediate(
                context,
                TapMindAgentService.ACTION_HARD_KILL
            )
        }

        fun updateOverlayCoords(newX: Int, newY: Int) {
            val lp = windowLayoutParams ?: return
            if (!isAttached || container.parent == null) return
            val bounds = computePositionLimits()
            val (clampedX, clampedY) = clampBallCoordinates(newX, newY, bounds)
            lp.x = clampedX
            lp.y = clampedY
            savedBallX = clampedX
            savedBallY = clampedY
            runCatching {
                windowManager.updateViewLayout(container, lp)
            }
        }

        orb.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeFlingAnimator?.cancel()
                    activeFlingAnimator = null
                    val lp = windowLayoutParams
                    val (curX, curY) = if (lp != null) lp.x to lp.y else resolveInitialOrSavedPosition()
                    initialWindowX = curX
                    initialWindowY = curY
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    v.alpha = 0.84f
                    v.scaleX = 0.92f
                    v.scaleY = 0.92f
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (!isDragging && hypot(dx.toDouble(), dy.toDouble()) > touchSlopPx) {
                        isDragging = true
                        v.scaleX = 1.06f
                        v.scaleY = 1.06f
                        v.alpha = 0.95f
                    }
                    if (isDragging) {
                        updateOverlayCoords(initialWindowX + dx, initialWindowY + dy)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f

                    if (isDragging) {
                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000, 6000f)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val vy = velocityTracker?.yVelocity ?: 0f
                        velocityTracker?.recycle()
                        velocityTracker = null

                        val bounds = computePositionLimits()
                        val startX = windowLayoutParams?.x ?: savedBallX ?: bounds.maxX
                        val startY = windowLayoutParams?.y ?: savedBallY ?: bounds.minY
                        val (targetX, targetY) = computeFlingDestination(
                            currentX = startX,
                            currentY = startY,
                            velocityX = vx,
                            velocityY = vy,
                            bounds = bounds
                        )

                        if (targetX != startX || targetY != startY) {
                            activeFlingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                                duration = 260L
                                interpolator = DecelerateInterpolator(1.8f)
                                addUpdateListener { anim ->
                                    val frac = anim.animatedValue as Float
                                    val ix = (startX + (targetX - startX) * frac).roundToInt()
                                    val iy = (startY + (targetY - startY) * frac).roundToInt()
                                    updateOverlayCoords(ix, iy)
                                }
                                addListener(object : android.animation.AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: android.animation.Animator) {
                                        persistBallPosition(targetX, targetY)
                                    }
                                })
                                start()
                            }
                        } else {
                            persistBallPosition(startX, startY)
                        }
                    } else {
                        velocityTracker?.recycle()
                        velocityTracker = null
                        v.performClick()
                        triggerStopAgentNow()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                    velocityTracker?.recycle()
                    velocityTracker = null
                    if (isDragging) {
                        val lp = windowLayoutParams
                        if (lp != null) persistBallPosition(lp.x, lp.y)
                    }
                    isDragging = false
                    true
                }

                else -> false
            }
        }
    }

    private fun dpToPx(dp: Float): Float {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics
        )
    }

    data class BallBounds(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    )

    companion object {
        private const val TAG = "OnScreenHudOverlay"
        private const val PREFS_NAME = "tapmind_hud_ball_prefs"
        private const val KEY_BALL_X = "hud_ball_x"
        private const val KEY_BALL_Y = "hud_ball_y"

        private val activeInstances = CopyOnWriteArrayList<WeakReference<OnScreenHudOverlay>>()

        private fun registerInstance(instance: OnScreenHudOverlay) {
            activeInstances.removeAll { it.get() == null || it.get() === instance }
            activeInstances.add(WeakReference(instance))
        }

        /**
         * Detaches or restores ALL live floating ball overlays (Accessibility + Fallback)
         * synchronously around AI screenshots and synthetic gestures.
         */
        fun setAllTemporarilyHiddenForClick(hidden: Boolean): Boolean {
            var anyDetached = false
            val snapshot = activeInstances.toList()
            for (ref in snapshot) {
                val overlay = ref.get()
                if (overlay == null) {
                    activeInstances.remove(ref)
                    continue
                }
                if (overlay.setTemporarilyHiddenForClick(hidden)) {
                    anyDetached = true
                }
            }
            return anyDetached
        }

        internal fun clampBallCoordinates(x: Int, y: Int, bounds: BallBounds): Pair<Int, Int> {
            val cx = x.coerceIn(bounds.minX, bounds.maxX.coerceAtLeast(bounds.minX))
            val cy = y.coerceIn(bounds.minY, bounds.maxY.coerceAtLeast(bounds.minY))
            return cx to cy
        }

        /**
         * Pure-Kotlin fling destination calculator so flicking/tossing the ball glides smoothly
         * and lands inside visible screen bounds, while gentle placement stays exactly where dropped.
         */
        internal fun computeFlingDestination(
            currentX: Int,
            currentY: Int,
            velocityX: Float,
            velocityY: Float,
            bounds: BallBounds
        ): Pair<Int, Int> {
            val speed = hypot(velocityX.toDouble(), velocityY.toDouble())
            if (speed < 480.0) {
                return clampBallCoordinates(currentX, currentY, bounds)
            }
            val projectedX = currentX + (velocityX * 0.22f).roundToInt()
            val projectedY = currentY + (velocityY * 0.22f).roundToInt()
            return clampBallCoordinates(projectedX, projectedY, bounds)
        }
    }
}
