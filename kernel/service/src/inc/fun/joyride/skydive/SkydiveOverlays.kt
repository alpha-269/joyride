package inc.`fun`.joyride.skydive

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams.*
import android.widget.*
import inc.`fun`.joyride.R
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** The cursor, ink and messages never intercept user touches. */
internal class SkydiveOverlays(private val ax: SkydiveWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
    private val banner = SkydiveAnnouncement(ax, announcementMs)
    private val ink = SkydiveInk(ax)
    private val pointer = SkydivePointer(ax)
    private var controlPill: View? = null
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(banner, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) })
    }
    init {
        pointer.connecting()
        wm.addView(layer, layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON))
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun setSessionControls(onInterrupt: (() -> Unit)?, onStop: () -> Unit) {
        removeControls()
        val params = layout(WRAP_CONTENT, WRAP_CONTENT, 0).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = dp(12)
            y = dp(96)
            title = "Joyride controls"
        }
        val row = LinearLayout(ax).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xe6141418.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(maxOf(1, dp(1)), 0x33ffffff)
            }
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        fun pillLabel(text: String, color: Int, tap: () -> Unit): TextView {
            val view = TextView(ax).apply {
                this.text = text
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(color)
                gravity = Gravity.CENTER
                minHeight = dp(32)
                setPadding(dp(10), dp(4), dp(10), dp(4))
            }
            var startRawX = 0f
            var startRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            val slop = ViewConfiguration.get(ax).scaledTouchSlop
            view.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = ev.rawX
                        startRawY = ev.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - startRawX).roundToInt()
                        val dy = (ev.rawY - startRawY).roundToInt()
                        if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                        if (moved) {
                            params.x = startX + dx
                            params.y = startY - dy
                            if (row.parent != null) wm.updateViewLayout(row, params)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            v.performClick()
                            tap()
                        }
                        true
                    }
                    else -> false
                }
            }
            return view
        }

        if (onInterrupt != null) {
            row.addView(pillLabel(ax.getString(R.string.overlay_interrupt), 0xff67b3ff.toInt(), onInterrupt))
            row.addView(
                View(ax).apply { setBackgroundColor(0x28ffffff) },
                LinearLayout.LayoutParams(maxOf(1, dp(1)), dp(18)).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                },
            )
        }
        row.addView(pillLabel(ax.getString(R.string.overlay_stop), 0xfffca5a5.toInt(), onStop))
        controlPill = row
        wm.addView(row, params)
    }

    private fun removeControls() {
        val pill = controlPill ?: return
        controlPill = null
        if (pill.parent != null) wm.removeViewImmediate(pill)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    fun showEndPill(message: String): Boolean {
        if (SkydiveWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(0xff101014.toInt())
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1) - 1), 0x55ffffff)
            }
            text = message
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(notice, layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topInset + dp(6)
            title = "Joyride session end"
        })
        ax.keepEndPill(notice, 5_000L)
        return true
    }

    override fun close() {
        removeControls()
        targetChanged(false)
        if (layer.parent != null) wm.removeViewImmediate(layer)
    }
}
