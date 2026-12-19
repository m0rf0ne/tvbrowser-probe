package app.tvbrowser.probe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View

/**
 * Speist Eingaben als echte Android-Events (MotionEvent/KeyEvent) in die WebView ein.
 * Nur so entsteht für die Webseite eine "User Activation" – Voraussetzung für
 * play() mit Ton und requestFullscreen(). (Premortem, Risiko 1)
 */
class Injector(
    private val act: MainActivity,
    private val cursor: CursorView,
    private val target: () -> View,
) {
    private val h = Handler(Looper.getMainLooper())

    fun move(dx: Float, dy: Float) {
        cursor.moveBy(dx, dy)
        hover()
    }

    /** D-Pad: Am Bildschirmrand wird statt weiterzubewegen gescrollt. */
    fun moveWithEdgeScroll(dx: Float, dy: Float) {
        val (ox, oy) = cursor.moveBy(dx, dy)
        if (ox != 0f || oy != 0f) scroll(-ox * 3, -oy * 3)
        hover()
    }

    fun hover() {
        val e = ev(SystemClock.uptimeMillis(), MotionEvent.ACTION_HOVER_MOVE, cursor.cx, cursor.cy,
            InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0)
        target().dispatchGenericMotionEvent(e)
        e.recycle()
    }

    fun click() = tapAt(cursor.cx, cursor.cy)

    fun tapAt(x: Float, y: Float) {
        val v = target()
        val mouse = act.settings.clickMode == "mouse"
        val src = if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        val tool = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        val btn = if (mouse) MotionEvent.BUTTON_PRIMARY else 0
        val downTime = SystemClock.uptimeMillis()
        val d = ev(downTime, MotionEvent.ACTION_DOWN, x, y, src, tool, btn)
        v.dispatchTouchEvent(d)
        d.recycle()
        h.postDelayed({
            val u = ev(downTime, MotionEvent.ACTION_UP, x, y, src, tool, 0)
            v.dispatchTouchEvent(u)
            u.recycle()
        }, 50)
        cursor.pulse()
    }

    /** dx/dy = Fingerbewegung (natürliches Scrollen: Finger hoch → Seite nach unten). */
    fun scroll(dx: Float, dy: Float) {
        if (act.settings.scrollMode == "js") {
            act.jsScroll(cursor.cx, cursor.cy, -dx, -dy)
            return
        }
        val e = ev(SystemClock.uptimeMillis(), MotionEvent.ACTION_SCROLL, cursor.cx, cursor.cy,
            InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, 0,
            vScroll = dy / 30f, hScroll = -dx / 30f)
        target().dispatchGenericMotionEvent(e)
        e.recycle()
    }

    fun key(code: Int) {
        val v = target()
        val t = SystemClock.uptimeMillis()
        v.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        v.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
    }

    /** @return false, wenn der Text Zeichen ohne Tastaturbelegung enthält (dann JS-Fallback). */
    fun text(s: String): Boolean {
        val evs = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(s.toCharArray()) ?: return false
        val v = target()
        evs.forEach { v.dispatchKeyEvent(it) }
        return true
    }

    private fun ev(
        downTime: Long, action: Int, x: Float, y: Float, source: Int, toolType: Int, buttonState: Int,
        vScroll: Float = 0f, hScroll: Float = 0f,
    ): MotionEvent {
        val props = MotionEvent.PointerProperties().apply { id = 0; this.toolType = toolType }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y; pressure = 1f; size = 1f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        }
        return MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, 1, arrayOf(props), arrayOf(coords),
            0, buttonState, 1f, 1f, 0, 0, source, 0
        )
    }
}

/** Sichtbarer Mauszeiger über der WebView (fängt selbst keine Eingaben ab). */
class CursorView(ctx: Context) : View(ctx) {
    var cx = 0f; private set
    var cy = 0f; private set
    private var initialized = false
    private var pulseUntil = 0L
    private val d = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF141B2D.toInt(); style = Paint.Style.STROKE; strokeWidth = 1.5f * d; strokeJoin = Paint.Join.ROUND
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA6D5DFC.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f * d
    }
    private val arrow = Path().apply {
        moveTo(0f, 0f); lineTo(0f, 22f * d); lineTo(6f * d, 16.5f * d); lineTo(10f * d, 25f * d)
        lineTo(13.5f * d, 23.5f * d); lineTo(9.5f * d, 15f * d); lineTo(17f * d, 15f * d); close()
    }

    init {
        isClickable = false; isFocusable = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (!initialized && w > 0) { cx = w / 2f; cy = h / 2f; initialized = true }
        cx = cx.coerceIn(0f, w.toFloat()); cy = cy.coerceIn(0f, h.toFloat())
    }

    /** @return Überlauf (wie weit über den Rand hinaus bewegt wurde) */
    fun moveBy(dx: Float, dy: Float): Pair<Float, Float> {
        val nx = cx + dx; val ny = cy + dy
        cx = nx.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        cy = ny.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
        invalidate()
        return (nx - cx) to (ny - cy)
    }

    fun moveTo(x: Float, y: Float) { moveBy(x - cx, y - cy) }

    fun pulse() { pulseUntil = SystemClock.uptimeMillis() + 180; invalidate(); postInvalidateDelayed(200) }

    override fun onDraw(canvas: Canvas) {
        if (SystemClock.uptimeMillis() < pulseUntil) canvas.drawCircle(cx, cy, 16f * d, ring)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.drawPath(arrow, fill)
        canvas.drawPath(arrow, stroke)
        canvas.restore()
    }
}
