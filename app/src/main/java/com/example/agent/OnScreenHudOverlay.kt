package com.example.agent

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Renders a sleek, non-blocking Heads-Up HUD Bar at the top of the screen
 * using TYPE_ACCESSIBILITY_OVERLAY (requires NO extra permission beyond AccessibilityService).
 *
 * Uses FLAG_NOT_FOCUSABLE and FLAG_NOT_TOUCH_MODAL so the user can freely touch, scroll,
 * and interact with the underlying app at all times while AI is active, and can:
 * - Click Next-Task Suggestion chips directly on the Top Bar (no typing or speaking needed!)
 * - Use 🎙️ Mic, ⏸/▶ Pause/Resume, or ✖ Hard-Kill
 * - Approve/Reject error solutions directly from the Top Bar.
 */
class OnScreenHudOverlay(
    private val context: Context,
    private val useApplicationOverlay: Boolean = false
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootContainer: LinearLayout? = null
    private var badgeView: TextView? = null
    private var statusTextView: TextView? = null
    private var pauseResumeButton: TextView? = null
    private var micButton: TextView? = null
    private var closeStopButton: TextView? = null
    private var alternativesRow: LinearLayout? = null
    private var altAcceptButton: TextView? = null
    private var altRetrySameButton: TextView? = null
    private var suggestionsScrollContainer: HorizontalScrollView? = null
    private var suggestionsRow: LinearLayout? = null

    private var isAttached = false
    @Volatile
    private var shouldStayVisible = false
    @Volatile
    private var userClosedLatch = false
    @Volatile
    private var temporaryHideDepth = 0
    private val isTemporarilyHidden: Boolean
        get() = temporaryHideDepth > 0
    private var lastRenderedSuggestions: List<String> = emptyList()
    private var lastBadgeColor: Int = 0
    private var windowLayoutParams: WindowManager.LayoutParams? = null

    fun allowShowAfterNewUserStart() {
        userClosedLatch = false
    }

    // Latest HUD state cached so updates arriving while temporarily hidden render cleanly on fresh views
    private var latestBadge: String = "LIVE"
    private var latestStatusText: String = ""
    private var latestIsListeningMic: Boolean = false
    private var latestSuggestions: List<String> = emptyList()
    private var latestAltLabel: String? = null
    private var pendingShowRunnable: Runnable? = null

    // Dynamic callbacks bound ONCE to views so frequent showOrUpdate() calls never interrupt active button taps!
    @Volatile
    private var currentIsPaused: Boolean = false
    private var currentAcceptAltCallback: (() -> Unit)? = null
    private var currentRefuseAltCallback: (() -> Unit)? = null

    /**
     * Temporarily detaches the HUD overlay window completely from WindowManager (`removeViewImmediate`)
     * during physical touch dispatch or screenshots.
     *
     * CRITICAL: Disposes `rootContainer` on every detach so Android's `WindowManager.addView()` ALWAYS gets
     * a fresh View/RenderNode tree on re-attach instead of reusing a torn-down `Surface` (which causes
     * `E/Surface: getSlotFromBufferLocked: unknown buffer: 0x0`).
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
        rootContainer = null
        badgeView = null
        statusTextView = null
        pauseResumeButton = null
        micButton = null
        closeStopButton = null
        alternativesRow = null
        altAcceptButton = null
        altRetrySameButton = null
        suggestionsScrollContainer = null
        suggestionsRow = null
        lastRenderedSuggestions = emptyList()
        lastBadgeColor = 0
    }

    private fun detachContainerSafely(container: LinearLayout?): Boolean {
        val wasAttached = isAttached || (container != null && (container.isAttachedToWindow || container.parent != null))
        isAttached = false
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
            Log.w(TAG, "Failed to toggle temporary HUD attachment: ${e.message}")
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
        val minOffsetPx = dpToPx(44f).toInt()
        return maxOf(statusBarPx + dpToPx(10f).toInt(), minOffsetPx)
    }

    private fun attachOverlayToWindowManager(container: LinearLayout) {
        if (isAttached) return
        if (container.parent != null || container.isAttachedToWindow) {
            runCatching { windowManager.removeViewImmediate(container) }
        }
        container.visibility = View.VISIBLE
        val safeTopY = resolveStatusBarTopOffsetPx()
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
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // Position cleanly below Android's status bar & camera cutout so SystemUI never steals taps!
            y = safeTopY
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }.also { windowLayoutParams = it }

        params.y = safeTopY
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        windowManager.addView(container, params)
        isAttached = true
    }

    private fun applyCachedStateToViews() {
        badgeView?.text = latestBadge.take(18)
        val badgeColor = when {
            latestIsListeningMic -> Color.parseColor("#10B981")
            currentIsPaused -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#00F5D4")
        }
        if (badgeColor != lastBadgeColor || badgeView?.background == null) {
            lastBadgeColor = badgeColor
            badgeView?.background = GradientDrawable().apply {
                cornerRadius = dpToPx(6f)
                setColor(badgeColor)
            }
        }

        statusTextView?.text = latestStatusText
        pauseResumeButton?.text = if (currentIsPaused) "▶" else "⏸"
        micButton?.text = if (latestIsListeningMic) "🎙️..." else "🎙️"

        // Error Solution / 2-Strike Alternative row
        if (!latestAltLabel.isNullOrBlank() &&
            currentAcceptAltCallback != null &&
            currentRefuseAltCallback != null
        ) {
            alternativesRow?.visibility = View.VISIBLE
            altAcceptButton?.text = "✓ $latestAltLabel"
            altRetrySameButton?.text = "↻ दूसरा तरीका ट्राई करें"
        } else {
            alternativesRow?.visibility = View.GONE
        }

        // 1-Tap Clickable Next Task Suggestions Row right inside the Top Popup Bar!
        val sRow = suggestionsRow
        val sScroll = suggestionsScrollContainer
        val normalizedSuggestions = latestSuggestions.take(3)
        if (sRow != null && sScroll != null) {
            if (normalizedSuggestions.isEmpty()) {
                sScroll.visibility = View.GONE
                if (lastRenderedSuggestions.isNotEmpty()) {
                    sRow.removeAllViews()
                    lastRenderedSuggestions = emptyList()
                }
            } else {
                sScroll.visibility = View.VISIBLE
                if (normalizedSuggestions != lastRenderedSuggestions || sRow.childCount == 0) {
                    sRow.removeAllViews()
                    normalizedSuggestions.forEachIndexed { idx, taskText ->
                        val chip = createSuggestionChipButton(idx + 1, taskText)
                        bindChipClick(chip) {
                            TapMindAgentService.startTask(
                                context = context,
                                userCommand = taskText,
                                fromNotification = true
                            )
                        }
                        sRow.addView(chip)
                    }
                    lastRenderedSuggestions = normalizedSuggestions
                }
            }
        }
    }

    fun showOrUpdate(
        badge: String,
        statusText: String,
        isPaused: Boolean,
        isListeningMic: Boolean,
        suggestedNextTasks: List<String> = emptyList(),
        alternativeProposalLabel: String? = null,
        onAcceptAlternative: (() -> Unit)? = null,
        onRefuseAndRetrySame: (() -> Unit)? = null
    ) {
        if (userClosedLatch) {
            return
        }
        val runnable = Runnable {
            try {
                if (userClosedLatch) return@Runnable
                latestBadge = badge
                latestStatusText = statusText
                currentIsPaused = isPaused
                latestIsListeningMic = isListeningMic
                latestSuggestions = suggestedNextTasks
                latestAltLabel = alternativeProposalLabel
                currentAcceptAltCallback = onAcceptAlternative
                currentRefuseAltCallback = onRefuseAndRetrySame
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
                Log.w(TAG, "Failed to show/update OnScreenHudOverlay: ${e.message}")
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
                Log.w(TAG, "Failed to hide OnScreenHudOverlay: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachAction.run()
        } else {
            mainHandler.post(detachAction)
        }
    }

    /**
     * Binds a rock-solid native Android click & touch-up handler to HUD action buttons (Close, Pause, Mic, Alt).
     * Inside `TYPE_ACCESSIBILITY_OVERLAY` with `FLAG_NOT_FOCUSABLE`, slight finger drift or rapid view updates
     * can occasionally cancel standard `OnClickListener`, so we fire on BOTH `ACTION_UP` inside generous
     * bounds AND `OnClickListener` (deduped by 280ms) so `✖ Close`, `⏸/▶`, and `🎙️` ALWAYS work on 1st tap!
     */
    private fun bindHudPillClick(
        view: View,
        allowDuringGesture: Boolean = true,
        onTap: () -> Unit
    ) {
        view.isClickable = true
        view.isFocusable = false
        view.isEnabled = true
        var lastTriggerUptime = 0L
        val slopPadPx = dpToPx(14f)

        fun fireOnceIfAllowed() {
            if (!allowDuringGesture && (isTemporarilyHidden || TapMindAccessibilityService.isAiDispatchingGesture)) {
                return
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastTriggerUptime > 280L) {
                lastTriggerUptime = now
                onTap()
            }
        }

        view.setOnClickListener {
            fireOnceIfAllowed()
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.alpha = 0.65f
                    v.scaleX = 0.95f
                    v.scaleY = 0.95f
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                    val insideBounds = event.x >= -slopPadPx && event.x <= v.width + slopPadPx &&
                        event.y >= -slopPadPx && event.y <= v.height + slopPadPx
                    if (insideBounds) {
                        v.performClick()
                        fireOnceIfAllowed()
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1.0f
                    v.scaleX = 1.0f
                    v.scaleY = 1.0f
                    false
                }
                else -> false
            }
        }
    }

    /**
     * Responsive 1-tap click binding for suggestion chips inside HorizontalScrollView:
     * uses standard Android `setOnClickListener` with non-consuming visual press feedback
     * so quick taps always fire while horizontal dragging still scrolls smoothly.
     */
    private fun bindChipClick(view: View, onTap: () -> Unit) {
        view.isClickable = true
        view.isFocusable = false
        view.isEnabled = true
        var lastTriggerUptime = 0L

        view.setOnClickListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastTriggerUptime > 240L) {
                lastTriggerUptime = now
                view.alpha = 0.65f
                view.postDelayed({ view.alpha = 1.0f }, 120L)
                onTap()
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> v.alpha = 0.72f
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> v.alpha = 1.0f
            }
            false
        }
    }

    private fun ensureViewCreated() {
        if (rootContainer != null) return

        val outerWrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val horizontalMargin = dpToPx(8f).toInt()
            setPadding(horizontalMargin, dpToPx(4f).toInt(), horizontalMargin, dpToPx(4f).toInt())
        }

        val cardBg = GradientDrawable().apply {
            cornerRadius = dpToPx(18f)
            setColor(Color.parseColor("#F20B132B"))
            setStroke(dpToPx(1.5f).toInt(), Color.parseColor("#00F5D4"))
        }

        val cardColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            val padH = dpToPx(10f).toInt()
            val padV = dpToPx(8f).toInt()
            setPadding(padH, padV, padH, padV)
            elevation = dpToPx(10f)
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val badge = TextView(context).apply {
            setTextColor(Color.parseColor("#080D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpToPx(6f).toInt(), dpToPx(3f).toInt(), dpToPx(6f).toInt(), dpToPx(3f).toInt())
        }
        badgeView = badge

        val statusTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpToPx(7f).toInt()
                marginEnd = dpToPx(5f).toInt()
            }
            layoutParams = lp
        }
        statusTextView = statusTv

        val micBtn = createActionPillButton("🎙️", "#1E293B", "#00F5D4")
        bindHudPillClick(micBtn) {
            TapMindAgentService.triggerHudActionImmediate(
                context,
                TapMindAgentService.ACTION_VOICE_LISTEN
            )
        }
        micButton = micBtn

        val pauseBtn = createActionPillButton("⏸", "#1E293B", "#F59E0B")
        bindHudPillClick(pauseBtn) {
            val action = if (currentIsPaused) {
                TapMindAgentService.ACTION_RESUME
            } else {
                TapMindAgentService.ACTION_PAUSE
            }
            TapMindAgentService.triggerHudActionImmediate(context, action)
        }
        pauseResumeButton = pauseBtn

        val closeBtn = createActionPillButton("✖ Close", "#F43F5E", "#FFFFFF", isWideLabel = true)
        bindHudPillClick(closeBtn) {
            hide(explicitUserClose = true)
            TapMindAgentService.markHardKilledByUser(context)
            TapMindAgentService.triggerHudActionImmediate(
                context,
                TapMindAgentService.ACTION_HARD_KILL
            )
        }
        closeStopButton = closeBtn

        topRow.addView(badge)
        topRow.addView(statusTv)
        topRow.addView(micBtn)
        topRow.addView(pauseBtn)
        topRow.addView(closeBtn)

        // Row 2: Visible when AI proposes an error fix or alternative source
        val altRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(7f).toInt()
            }
            layoutParams = lp
        }

        val acceptBtn = TextView(context).apply {
            isClickable = true
            setTextColor(Color.parseColor("#080D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dpToPx(44f).toInt()
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(10f)
                setColor(Color.parseColor("#00F5D4"))
            }
            setPadding(dpToPx(10f).toInt(), dpToPx(8f).toInt(), dpToPx(10f).toInt(), dpToPx(8f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(6f).toInt()
            }
        }
        bindHudPillClick(acceptBtn) {
            alternativesRow?.visibility = View.GONE
            currentAcceptAltCallback?.invoke()
        }
        altAcceptButton = acceptBtn

        val retryBtn = TextView(context).apply {
            isClickable = true
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dpToPx(44f).toInt()
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(10f)
                setColor(Color.parseColor("#334155"))
                setStroke(dpToPx(1f).toInt(), Color.parseColor("#94A3B8"))
            }
            setPadding(dpToPx(10f).toInt(), dpToPx(8f).toInt(), dpToPx(10f).toInt(), dpToPx(8f).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bindHudPillClick(retryBtn) {
            alternativesRow?.visibility = View.GONE
            currentRefuseAltCallback?.invoke()
        }
        altRetrySameButton = retryBtn

        altRow.addView(acceptBtn)
        altRow.addView(retryBtn)
        alternativesRow = altRow

        // Row 3: 1-Tap Clickable Next Task Suggestions right inside the Top Popup Bar!
        val scrollContainer = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(7f).toInt()
            }
            layoutParams = lp
        }
        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        scrollContainer.addView(chipsRow)
        suggestionsScrollContainer = scrollContainer
        suggestionsRow = chipsRow

        cardColumn.addView(topRow)
        cardColumn.addView(altRow)
        cardColumn.addView(scrollContainer)
        outerWrapper.addView(cardColumn)
        rootContainer = outerWrapper
    }

    private fun createSuggestionChipButton(index: Int, suggestionText: String): TextView {
        return TextView(context).apply {
            isClickable = true
            text = "▶ $index. $suggestionText"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dpToPx(48f).toInt()
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(12f)
                setColor(Color.parseColor("#1E293B"))
                setStroke(dpToPx(1.2f).toInt(), Color.parseColor("#00F5D4"))
            }
            setPadding(
                dpToPx(12f).toInt(),
                dpToPx(8f).toInt(),
                dpToPx(12f).toInt(),
                dpToPx(8f).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dpToPx(6f).toInt()
            }
        }
    }

    private fun createActionPillButton(
        symbol: String,
        bgColorHex: String,
        textColorHex: String,
        isWideLabel: Boolean = false
    ): TextView {
        return TextView(context).apply {
            isClickable = true
            text = symbol
            setTextColor(Color.parseColor(textColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isWideLabel) 12f else 14f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = dpToPx(11f)
                setColor(Color.parseColor(bgColorHex))
                setStroke(dpToPx(1f).toInt(), Color.parseColor("#475569"))
            }
            val heightPx = dpToPx(48f).toInt()
            val widthPx = if (isWideLabel) LinearLayout.LayoutParams.WRAP_CONTENT else dpToPx(48f).toInt()
            if (isWideLabel) {
                setPadding(dpToPx(12f).toInt(), 0, dpToPx(12f).toInt(), 0)
            }
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx).apply {
                marginStart = dpToPx(5f).toInt()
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

    companion object {
        private const val TAG = "OnScreenHudOverlay"
    }
}
