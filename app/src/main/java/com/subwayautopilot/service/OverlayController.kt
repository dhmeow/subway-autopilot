package com.subwayautopilot.service

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.subwayautopilot.R
import com.subwayautopilot.state.AutopilotPhase
import com.subwayautopilot.state.AutopilotSnapshot
import com.subwayautopilot.vision.HazardType
import com.subwayautopilot.vision.SimDebug
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Floating control panel drawn with TYPE_APPLICATION_OVERLAY.
 *
 * - Drag the header to move it.
 * - Drag the bottom strip to resize it.
 * - Tap the minus/plus control to collapse or expand it.
 * - Position, size and collapsed state are saved offline.
 *
 * The window is NOT_FOCUSABLE, so the game keeps input focus. All methods
 * must be called on the main thread.
 */
class OverlayController(
    private val context: Context,
    private val onStart: () -> Unit,
    private val onPause: () -> Unit,
    private val onStop: () -> Unit
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val prefs: SharedPreferences =
        context.getSharedPreferences(LAYOUT_PREFS, Context.MODE_PRIVATE)
    private val density = context.resources.displayMetrics.density

    private var root: FrameLayout? = null
    private var panel: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null

    private var grip: ImageView? = null
    private var titleView: TextView? = null
    private var pillView: TextView? = null
    private var collapseView: TextView? = null
    private var statusView: TextView? = null
    private var detailView: TextView? = null
    private var metricsRow: LinearLayout? = null
    private var fpsValue: TextView? = null
    private var detectValue: TextView? = null
    private var coinsValue: TextView? = null
    private var buttonsRow: LinearLayout? = null
    private var startButton: TextView? = null
    private var pauseButton: TextView? = null
    private var stopButton: TextView? = null
    private var footer: FrameLayout? = null
    private var resizeIcon: ImageView? = null
    private var debugView: DebugView? = null
    private var debugVisible = false

    private var collapsed = false
    private var expandedHeight = 0

    private var dragOriginX = 0f
    private var dragOriginY = 0f
    private var dragStartX = 0
    private var dragStartY = 0
    private var resizing = false
    private var resizeStartRawX = 0f
    private var resizeStartRawY = 0f
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0

    private var lastPillText = ""
    private var lastStatusText = ""
    private var lastDetailText = ""
    private var lastFpsText = ""
    private var lastDetectText = ""
    private var lastCoinsText = ""
    private var lastStartText = ""
    private var lastStartEnabled: Boolean? = null
    private var lastPauseEnabled: Boolean? = null
    private var lastStopEnabled: Boolean? = null

    /**
     * Bounds of the panel in screen-normalised coordinates {l, t, r, b}.
     * The vision engine excludes this area if it appears in a capture.
     */
    @Volatile
    var normBounds: FloatArray? = null
        private set

    fun show(): Boolean {
        if (root != null) return true

        val screen = realScreenSize()
        val maxW = max(dp(MIN_WIDTH_DP), screen.x - dp(8))
        val minW = min(dp(MIN_WIDTH_DP), maxW)
        val defaultW = dp(DEFAULT_WIDTH_DP)
        val width = prefs.getInt(KEY_WIDTH, defaultW).coerceIn(minW, maxW)

        val maxH = max(dp(MIN_HEIGHT_DP), min((screen.y * 0.58f).roundToInt(), dp(MAX_HEIGHT_DP)))
        val minH = min(dp(MIN_HEIGHT_DP), maxH)
        expandedHeight = prefs.getInt(KEY_EXPANDED_HEIGHT, dp(DEFAULT_HEIGHT_DP)).coerceIn(minH, maxH)
        collapsed = prefs.getBoolean(KEY_COLLAPSED, false)
        val height = if (collapsed) dp(COLLAPSED_HEIGHT_DP) else expandedHeight

        val defaultX = dp(10)
        val defaultY = dp(54)
        val x = prefs.getInt(KEY_X, defaultX).coerceIn(0, max(0, screen.x - width))
        val y = prefs.getInt(KEY_Y, defaultY).coerceIn(0, max(0, screen.y - height))

        val layoutParams = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            windowAnimations = android.R.style.Animation_Toast
        }

        val container = buildViews()
        return try {
            wm.addView(container, layoutParams)
            root = container
            params = layoutParams
            resetRenderCache()
            applyCollapsedState(false)
            container.post { publishBounds() }
            Log.i(TAG, "Overlay shown at $x,$y ${width}x$height")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Could not add overlay window", t)
            root = null
            params = null
            false
        }
    }

    fun remove() {
        val view = root ?: return
        root = null
        params = null
        normBounds = null
        try {
            wm.removeViewImmediate(view)
        } catch (t: Throwable) {
            Log.w(TAG, "Overlay was already removed", t)
        }
    }

    fun render(snapshot: AutopilotSnapshot) {
        if (root == null) return

        val pillText: String
        val pillBg: Int
        val pillColor: Int
        when {
            !snapshot.running || snapshot.phase == AutopilotPhase.IDLE -> {
                pillText = context.getString(R.string.overlay_pill_idle)
                pillBg = R.drawable.bg_pill_idle
                pillColor = context.getColor(R.color.text_secondary)
            }
            snapshot.paused || snapshot.phase == AutopilotPhase.PAUSED -> {
                pillText = context.getString(R.string.overlay_pill_paused)
                pillBg = R.drawable.bg_pill_warn
                pillColor = context.getColor(R.color.accent_amber)
            }
            snapshot.phase == AutopilotPhase.STARTING || !snapshot.captureReady -> {
                pillText = context.getString(R.string.overlay_pill_starting)
                pillBg = R.drawable.bg_pill_idle
                pillColor = context.getColor(R.color.accent_blue)
            }
            snapshot.phase == AutopilotPhase.ERROR -> {
                pillText = context.getString(R.string.overlay_pill_error)
                pillBg = R.drawable.bg_pill_bad
                pillColor = context.getColor(R.color.accent_red)
            }
            snapshot.phase == AutopilotPhase.WAITING_FOR_GAME -> {
                pillText = context.getString(R.string.overlay_pill_waiting)
                pillBg = R.drawable.bg_pill_idle
                pillColor = context.getColor(R.color.accent_blue)
            }
            else -> {
                pillText = context.getString(R.string.overlay_pill_running)
                pillBg = R.drawable.bg_pill_ok
                pillColor = context.getColor(R.color.accent_mint)
            }
        }
        if (pillText != lastPillText) {
            pillView?.text = pillText
            pillView?.setBackgroundResource(pillBg)
            pillView?.setTextColor(pillColor)
            lastPillText = pillText
        }

        val status = snapshot.statusLine.ifBlank { context.getString(R.string.overlay_pill_waiting) }
        if (status != lastStatusText) {
            statusView?.text = status
            lastStatusText = status
        }
        val detail = snapshot.detailLine
        if (detail != lastDetailText) {
            detailView?.text = detail
            lastDetailText = detail
        }

        val active = snapshot.running && !snapshot.paused
        val fpsText = if (active) String.format(java.util.Locale.US, "%.1f", snapshot.fps) else "—"
        if (fpsText != lastFpsText) {
            fpsValue?.text = fpsText
            lastFpsText = fpsText
        }

        val detectText = snapshot.detectionLabel.ifBlank { context.getString(R.string.overlay_detect_wait) }
        if (detectText != lastDetectText) {
            detectValue?.text = detectText
            detectValue?.setTextColor(
                when (detectText) {
                    context.getString(R.string.overlay_detect_clear) -> context.getColor(R.color.accent_mint)
                    context.getString(R.string.overlay_detect_hazard) -> context.getColor(R.color.accent_amber)
                    context.getString(R.string.overlay_detect_blind),
                    context.getString(R.string.overlay_detect_error) -> context.getColor(R.color.accent_red)
                    else -> context.getColor(R.color.text_secondary)
                }
            )
            lastDetectText = detectText
        }

        val coinsText = snapshot.coinsEstimated.coerceAtLeast(0).toString()
        if (coinsText != lastCoinsText) {
            coinsValue?.text = coinsText
            lastCoinsText = coinsText
        }

        val paused = snapshot.paused || snapshot.phase == AutopilotPhase.PAUSED
        // Keep a literal START control in the panel. It becomes RESUME while
        // paused and is disabled while autopilot is already active.
        val startText = if (paused) {
            context.getString(R.string.overlay_resume)
        } else {
            context.getString(R.string.overlay_start)
        }
        val startEnabled = snapshot.running && paused
        updateButton(startButton, startText, startEnabled, START_BUTTON)
        updateButton(pauseButton, context.getString(R.string.overlay_pause), snapshot.running && !paused, PAUSE_BUTTON)
        updateButton(stopButton, context.getString(R.string.overlay_stop), snapshot.running, STOP_BUTTON)

        // Update debug overlay if visible.
        if (debugVisible && snapshot.debug != null) {
            debugView?.debug = snapshot.debug
            debugView?.playerLaneX = snapshot.debug?.playerX ?: 0.5f
            debugView?.visibility = View.VISIBLE
        } else if (debugView != null) {
            debugView?.visibility = if (debugVisible) View.VISIBLE else View.GONE
        }
    }

    /** Called after a rebuild so the next render fills every view again. */
    private fun resetRenderCache() {
        lastPillText = ""
        lastStatusText = ""
        lastDetailText = ""
        lastFpsText = ""
        lastDetectText = ""
        lastCoinsText = ""
        lastStartText = ""
        lastStartEnabled = null
        lastPauseEnabled = null
        lastStopEnabled = null
    }

    private fun updateButton(button: TextView?, text: String, enabled: Boolean, slot: Int) {
        if (button == null) return
        when (slot) {
            START_BUTTON -> {
                if (text != lastStartText) {
                    button.text = text
                    button.contentDescription = if (enabled) {
                        context.getString(R.string.overlay_resume)
                    } else {
                        context.getString(R.string.overlay_start)
                    }
                    lastStartText = text
                }
                if (lastStartEnabled != enabled) {
                    button.isEnabled = enabled
                    button.isClickable = enabled
                    button.alpha = if (enabled) 1f else 0.42f
                    lastStartEnabled = enabled
                }
            }
            PAUSE_BUTTON -> {
                if (text != button.text.toString()) button.text = text
                if (lastPauseEnabled != enabled) {
                    button.isEnabled = enabled
                    button.isClickable = enabled
                    button.alpha = if (enabled) 1f else 0.42f
                    lastPauseEnabled = enabled
                }
            }
            STOP_BUTTON -> {
                if (text != button.text.toString()) button.text = text
                if (lastStopEnabled != enabled) {
                    button.isEnabled = enabled
                    button.isClickable = enabled
                    button.alpha = if (enabled) 1f else 0.42f
                    lastStopEnabled = enabled
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // View construction
    // ---------------------------------------------------------------------

    private fun buildViews(): FrameLayout {
        val container = FrameLayout(context)

        val panelView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_overlay_panel)
            setPadding(dp(11), dp(10), dp(11), dp(8))
            clipToOutline = true
            elevation = dp(8).toFloat()
        }
        container.addView(
            panelView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        panel = panelView

        // Header: drag handle, title, status pill, collapse button.
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(24)
        )
        panelView.addView(header, headerLp)

        grip = ImageView(context).apply {
            setImageResource(R.drawable.ic_drag)
            setColorFilter(context.getColor(R.color.text_muted))
            contentDescription = context.getString(R.string.overlay_drag)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.addView(grip, LinearLayout.LayoutParams(dp(10), dp(16)).apply {
            marginEnd = dp(5)
        })

        titleView = TextView(context).apply {
            text = context.getString(R.string.overlay_title)
            setTextColor(context.getColor(R.color.accent_mint))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(9.5f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        pillView = TextView(context).apply {
            text = context.getString(R.string.overlay_pill_idle)
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(8f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.04f
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_pill_idle)
            setPadding(dp(6), dp(2), dp(6), dp(2))
            includeFontPadding = false
            maxLines = 1
        }
        header.addView(pillView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(4) })

        collapseView = TextView(context).apply {
            text = "–"
            contentDescription = context.getString(R.string.overlay_collapse)
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            includeFontPadding = false
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleCollapsed() }
        }
        header.addView(collapseView, LinearLayout.LayoutParams(dp(24), dp(24)).apply {
            marginStart = dp(2)
        })

        // Main status text.
        statusView = TextView(context).apply {
            text = context.getString(R.string.overlay_pill_waiting)
            setTextColor(context.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
        panelView.addView(statusView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(19)
        ).apply { topMargin = dp(5) })

        detailView = TextView(context).apply {
            text = ""
            setTextColor(context.getColor(R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(9.5f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
        panelView.addView(detailView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(15)
        ))

        // Metric tiles.
        val metrics = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        metricsRow = metrics
        panelView.addView(metrics, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })

        val (fpsTile, fpsText) = makeMetric(context.getString(R.string.overlay_fps_label), "—")
        fpsValue = fpsText
        val (detectTile, detectText) = makeMetric(
            context.getString(R.string.overlay_detect_label),
            context.getString(R.string.overlay_detect_wait)
        )
        detectValue = detectText
        val (coinsTile, coinsText) = makeMetric(context.getString(R.string.overlay_coins_label), "0")
        coinsValue = coinsText
        coinsValue?.setTextColor(context.getColor(R.color.accent_amber))

        metrics.addView(fpsTile)
        metrics.addView(detectTile)
        metrics.addView(coinsTile)

        // Control buttons.
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        buttonsRow = buttons
        panelView.addView(buttons, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
        ))

        startButton = makeButton(
            context.getString(R.string.overlay_start),
            R.drawable.bg_overlay_btn_primary,
            context.getColor(R.color.ink_on_mint),
            context.getString(R.string.btn_start)
        ) { onStart() }
        pauseButton = makeButton(
            context.getString(R.string.overlay_pause),
            R.drawable.bg_overlay_btn_neutral,
            context.getColor(R.color.text_primary),
            context.getString(R.string.overlay_pause)
        ) { onPause() }
        stopButton = makeButton(
            context.getString(R.string.overlay_stop),
            R.drawable.bg_overlay_btn_danger,
            context.getColor(R.color.overlay_stop_text),
            context.getString(R.string.btn_stop)
        ) { onStop() }
        buttons.addView(startButton)
        buttons.addView(pauseButton)
        buttons.addView(stopButton)
        updateButton(startButton, context.getString(R.string.overlay_start), false, START_BUTTON)
        updateButton(pauseButton, context.getString(R.string.overlay_pause), false, PAUSE_BUTTON)
        updateButton(stopButton, context.getString(R.string.overlay_stop), false, STOP_BUTTON)

        // Debug toggle (small button to show/hide the debug view).
        val debugToggle = makeButton(
            "DEBUG",
            R.drawable.bg_overlay_btn_neutral,
            context.getColor(R.color.text_primary),
            context.getString(R.string.settings_about_debug)
        ) { toggleDebug() }
        debugToggle.visibility = if (debugVisible) View.VISIBLE else View.GONE
        buttons.addView(debugToggle)
        updateButton(debugToggle, "DEBUG", debugVisible, DEBUG_BUTTON)

        // Bottom resize strip: drag horizontally or vertically.
        val footerBox = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.overlay_resize)
            setOnTouchListener(resizeTouchListener)
        }
        footer = footerBox
        panelView.addView(footerBox, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(16)
        ).apply { topMargin = dp(0) })

        resizeIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_resize)
            setColorFilter(context.getColor(R.color.text_muted))
            contentDescription = context.getString(R.string.overlay_resize)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        footerBox.addView(resizeIcon, FrameLayout.LayoutParams(dp(15), dp(15)).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            marginEnd = dp(1)
        })

        // Debug overlay view (mini-map of the playfield).
        debugView = DebugView(context).apply {
            visibility = if (debugVisible) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60)
            ).apply { topMargin = dp(4) }
        }
        panelView.addView(debugView!!)

        // Drag listeners on the header and its non-clickable labels.
        header.setOnTouchListener(dragTouchListener)
        titleView?.setOnTouchListener(dragTouchListener)
        grip?.setOnTouchListener(dragTouchListener)
        pillView?.setOnTouchListener(dragTouchListener)

        return container
    }

    private fun makeMetric(label: String, initial: String): Pair<LinearLayout, TextView> {
        val value = TextView(context).apply {
            text = initial
            setTextColor(context.getColor(R.color.text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
        }
        val labelView = TextView(context).apply {
            text = label
            setTextColor(context.getColor(R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(7.5f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding(0, dp(2), 0, 0)
        }
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_overlay_metric)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(value, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(labelView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            }
        }
        return tile to value
    }

    private fun makeButton(
        text: String,
        backgroundRes: Int,
        textColor: Int,
        description: String,
        action: () -> Unit
    ): TextView {
        return TextView(context).apply {
            this.text = text
            contentDescription = description
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(9.5f))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.05f
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setBackgroundResource(backgroundRes)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Collapse / drag / resize
    // ---------------------------------------------------------------------

    private fun toggleDebug() {
        debugVisible = !debugVisible
        debugView?.visibility = if (debugVisible) View.VISIBLE else View.GONE
        // The debug toggle button is the 4th button (index 3).
        // We find it by walking the buttons row.
        val row = buttonsRow ?: return
        for (i in 0 until row.childCount) {
            val view = row.getChildAt(i)
            if (view is TextView && view.contentDescription == context.getString(R.string.overlay_debug)) {
                view.alpha = if (debugVisible) 1f else 0.42f
                view.isEnabled = debugVisible
            }
        }
        prefs.edit().putBoolean(KEY_DEBUG, debugVisible).apply()
    }

    private fun toggleCollapsed() {
        collapsed = !collapsed
        prefs.edit().putBoolean(KEY_COLLAPSED, collapsed).apply()
        applyCollapsedState(true)
    }

    private fun applyCollapsedState(updateWindow: Boolean) {
        val p = params ?: return
        val bodyVisibility = if (collapsed) View.GONE else View.VISIBLE
        statusView?.visibility = bodyVisibility
        detailView?.visibility = bodyVisibility
        metricsRow?.visibility = bodyVisibility
        buttonsRow?.visibility = bodyVisibility
        footer?.visibility = bodyVisibility
        collapseView?.text = if (collapsed) "+" else "–"
        collapseView?.contentDescription = context.getString(
            if (collapsed) R.string.overlay_expand else R.string.overlay_collapse
        )

        if (collapsed) {
            p.height = dp(COLLAPSED_HEIGHT_DP)
        } else {
            val screen = realScreenSize()
            val maxH = max(dp(MIN_HEIGHT_DP), min((screen.y * 0.58f).roundToInt(), dp(MAX_HEIGHT_DP)))
            expandedHeight = expandedHeight.coerceIn(min(dp(MIN_HEIGHT_DP), maxH), maxH)
            p.height = expandedHeight
        }

        if (updateWindow) {
            val screen = realScreenSize()
            p.x = p.x.coerceIn(0, max(0, screen.x - p.width))
            p.y = p.y.coerceIn(0, max(0, screen.y - p.height))
            root?.let { wm.updateViewLayout(it, p) }
            publishBounds()
            persistLayout()
        }
    }

    private val dragTouchListener = View.OnTouchListener { _, event ->
        val p = params ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragOriginX = event.rawX
                dragOriginY = event.rawY
                dragStartX = p.x
                dragStartY = p.y
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val screen = realScreenSize()
                val newX = (dragStartX + (event.rawX - dragOriginX)).roundToInt()
                val newY = (dragStartY + (event.rawY - dragOriginY)).roundToInt()
                p.x = newX.coerceIn(0, max(0, screen.x - p.width))
                p.y = newY.coerceIn(0, max(0, screen.y - p.height))
                root?.let { wm.updateViewLayout(it, p) }
                publishBounds()
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                persistLayout()
                true
            }
            else -> false
        }
    }

    private val resizeTouchListener = View.OnTouchListener { _, event ->
        val p = params ?: return@OnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resizing = true
                resizeStartRawX = event.rawX
                resizeStartRawY = event.rawY
                resizeStartWidth = p.width
                resizeStartHeight = p.height
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!resizing) return@OnTouchListener false
                val screen = realScreenSize()
                val maxW = max(dp(MIN_WIDTH_DP), screen.x - dp(8))
                val minW = min(dp(MIN_WIDTH_DP), maxW)
                val maxH = max(dp(MIN_HEIGHT_DP), min((screen.y * 0.58f).roundToInt(), dp(MAX_HEIGHT_DP)))
                val minH = min(dp(MIN_HEIGHT_DP), maxH)

                val newW = (resizeStartWidth + (event.rawX - resizeStartRawX)).roundToInt().coerceIn(minW, maxW)
                p.width = newW
                if (!collapsed) {
                    val newH = (resizeStartHeight + (event.rawY - resizeStartRawY)).roundToInt().coerceIn(minH, maxH)
                    expandedHeight = newH
                    p.height = newH
                }
                p.x = p.x.coerceIn(0, max(0, screen.x - p.width))
                p.y = p.y.coerceIn(0, max(0, screen.y - p.height))
                root?.let { wm.updateViewLayout(it, p) }
                publishBounds()
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                resizing = false
                persistLayout()
                true
            }
            else -> false
        }
    }

    private fun persistLayout() {
        val p = params ?: return
        val editor = prefs.edit()
            .putInt(KEY_X, p.x)
            .putInt(KEY_Y, p.y)
            .putInt(KEY_WIDTH, p.width)
            .putBoolean(KEY_COLLAPSED, collapsed)
        if (!collapsed) {
            expandedHeight = p.height
            editor.putInt(KEY_EXPANDED_HEIGHT, p.height)
        }
        editor.apply()
    }

    private fun publishBounds() {
        val p = params ?: return
        val screen = realScreenSize()
        if (screen.x <= 0 || screen.y <= 0) return
        val left = p.x.toFloat() / screen.x
        val top = p.y.toFloat() / screen.y
        val right = (p.x + p.width).toFloat() / screen.x
        val bottom = (p.y + p.height).toFloat() / screen.y
        normBounds = floatArrayOf(left, top, right, bottom)
    }

    private fun realScreenSize(): Point {
        @Suppress("DEPRECATION")
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Point(dm.widthPixels, dm.heightPixels)
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    /** Pixel size at density scale, ignoring the system font scale. */
    private fun sp(value: Float): Float = value * density

    /** Draws the debug overlay packet (lane cells, hazard boxes, TTI) inside
     * the panel. Only visible when the debug flag is on and the snapshot
     * carries debug info.
     */
    private class DebugView(context: Context) : View(context) {
        private val paint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.FILL
        }
        private val linePaint = Paint().apply {
            isAntiAlias = true
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        private val textPaint = Paint().apply {
            isAntiAlias = true
            color = android.graphics.Color.WHITE
            textSize = 11f
            typeface = Typeface.create("monospace", Typeface.NORMAL)
        }

        var debug: com.subwayautopilot.vision.SimDebug? = null
        var playerLaneX: Float = 0.5f

        override fun onDraw(canvas: Canvas) {
            val debug = debug ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            // Background.
            paint.color = android.graphics.Color.argb(120, 0, 0, 0)
            canvas.drawRect(0f, 0f, w, h, paint)

            // Lane cells.
            for (cell in debug.laneCells) {
                paint.color = android.graphics.Color.argb(40, 120, 200, 255)
                canvas.drawRect(
                    cell.left * w, cell.top * h,
                    cell.right * w, cell.bottom * h,
                    paint
                )
                linePaint.color = android.graphics.Color.argb(120, 120, 200, 255)
                canvas.drawRect(
                    cell.left * w, cell.top * h,
                    cell.right * w, cell.bottom * h,
                    linePaint
                )
            }

            // Horizon line.
            val horizonY = debug.horizonY * h
            linePaint.color = android.graphics.Color.argb(180, 255, 255, 255)
            canvas.drawLine(0f, horizonY, w, horizonY, linePaint)

            // Player lane marker.
            paint.color = android.graphics.Color.argb(180, 255, 80, 80)
            canvas.drawCircle(debug.playerX * w, debug.horizonY * h + (h - debug.horizonY * h) * 0.5f, 4f, paint)

            // Hazards.
            for (hazard in debug.hazards) {
                val color = when (hazard.type) {
                    com.subwayautopilot.vision.HazardType.LOW_BARRIER -> android.graphics.Color.rgb(255, 220, 80)
                    com.subwayautopilot.vision.HazardType.HIGH_BARRIER -> android.graphics.Color.rgb(255, 140, 80)
                    com.subwayautopilot.vision.HazardType.TRAIN -> android.graphics.Color.rgb(140, 140, 140)
                    com.subwayautopilot.vision.HazardType.UNKNOWN -> android.graphics.Color.rgb(200, 100, 200)
                }
                paint.color = android.graphics.Color.argb(160, android.graphics.Color.red(color), android.graphics.Color.green(color), android.graphics.Color.blue(color))
                canvas.drawRect(
                    hazard.left * w, hazard.top * h,
                    hazard.right * w, hazard.bottom * h,
                    paint
                )
                linePaint.color = color
                canvas.drawRect(
                    hazard.left * w, hazard.top * h,
                    hazard.right * w, hazard.bottom * h,
                    linePaint
                )
                // TTI label.
                val ttiText = String.format("%.2fs", hazard.tti)
                textPaint.textAlign = Paint.Align.LEFT
                canvas.drawText(ttiText, hazard.left * w + 2f, hazard.top * h - 2f, textPaint)
            }

            // Legend.
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("DEBUG DATA · L1 L2 L3 · box = hazard · label = TTI", 4f, h - 4f, textPaint)
        }
    }

    companion object {
        private const val TAG = "SubwayAutopilotOverlay"
        private const val LAYOUT_PREFS = "overlay_layout"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_WIDTH = "width"
        private const val KEY_EXPANDED_HEIGHT = "expanded_height"
        private const val KEY_COLLAPSED = "collapsed"

        private const val DEFAULT_WIDTH_DP = 236
        private const val MIN_WIDTH_DP = 214
        private const val DEFAULT_HEIGHT_DP = 200
        private const val MIN_HEIGHT_DP = 190
        private const val MAX_HEIGHT_DP = 540
        private const val COLLAPSED_HEIGHT_DP = 42

        private const val START_BUTTON = 0
        private const val PAUSE_BUTTON = 1
        private const val STOP_BUTTON = 2
        private const val DEBUG_BUTTON = 3

        private const val KEY_DEBUG = "debug"
    }
}
