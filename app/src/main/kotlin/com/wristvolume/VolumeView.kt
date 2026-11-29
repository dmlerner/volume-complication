package com.wristvolume

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * Draws [ScreenState] (ring, number, name with picker dots, - and +) and reports crown turns, taps
 * and swipes. Tap on the name (top band) or swipe left = next target, swipe right = previous.
 */
class VolumeView(context: Context) : View(context) {
    interface Listener {
        /** Crown moved: whole points (positive = louder). */
        fun onCrown(points: Int)
        fun onMinus()
        fun onPlus()
        fun onMute()
        fun onRetry()
        /** Picker: +1 = next target, -1 = previous. */
        fun onPick(delta: Int)
        /** Any touch or crown input, to restart the idle timer. */
        fun onInput()
    }

    var listener: Listener? = null
    private var state = ScreenState("", "--", 0f, true, null)
    private val crown = CrownAccumulator(Tunables.CROWN_PX_PER_POINT)
    private val scrollFactor = ViewConfiguration.get(context).scaledVerticalScrollFactor

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD; color = Color.WHITE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val oval = RectF()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun show(s: ScreenState) {
        state = s
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val cx = w / 2
        val cy = height / 2f
        val alpha = if (state.dimmed) Tunables.DIM_ALPHA else 255
        val stroke = w * Tunables.RING_WIDTH
        val r = w / 2 - stroke

        ringPaint.strokeWidth = stroke
        oval.set(cx - r, cy - r, cx + r, cy + r)
        ringPaint.color = Color.argb(255, 40, 48, 54)
        canvas.drawArc(oval, 0f, 360f, false, ringPaint)
        if (state.fraction > 0f) {
            ringPaint.color = Color.argb(alpha, 79, 195, 247)
            canvas.drawArc(oval, -90f, 360f * state.fraction, false, ringPaint)
        }

        textPaint.color = Color.argb(255, 170, 180, 190)
        textPaint.textSize = w * Tunables.NAME_SIZE
        fitText(state.name, w * 0.55f)
        val nameY = cy - w * 0.27f
        canvas.drawText(state.name, cx, nameY, textPaint)
        if (state.count > 1) {
            // Picker dots under the name: the shown target filled, the others dim.
            val dotR = w * 0.012f
            val gap = w * 0.04f
            val x0 = cx - gap * (state.count - 1) / 2
            for (i in 0 until state.count) {
                dotPaint.color = if (i == state.index) Color.argb(255, 79, 195, 247) else Color.argb(255, 90, 100, 110)
                canvas.drawCircle(x0 + i * gap, nameY + w * 0.04f, dotR, dotPaint)
            }
        }

        val msg = state.message
        if (msg != null) {
            textPaint.color = Color.WHITE
            textPaint.textSize = w * 0.075f
            fitText(msg, w * 0.78f)
            canvas.drawText(msg, cx, cy, textPaint)
            textPaint.textSize = w * 0.06f
            textPaint.color = Color.argb(255, 170, 180, 190)
            canvas.drawText("tap to retry", cx, cy + w * 0.1f, textPaint)
            return
        }

        textPaint.color = Color.argb(alpha, 255, 255, 255)
        textPaint.textSize = w * Tunables.NUMBER_SIZE
        // Keep the number (or "mute") clear of the - and + signs.
        fitText(state.text, w * 0.5f)
        canvas.drawText(state.text, cx, cy + textPaint.textSize * 0.35f, textPaint)

        textPaint.color = Color.argb(255, 170, 180, 190)
        textPaint.textSize = w * Tunables.SIGN_SIZE
        val signY = cy + textPaint.textSize * 0.35f
        canvas.drawText("−", w * 0.15f, signY, textPaint)
        canvas.drawText("+", w * 0.85f, signY, textPaint)
    }

    /** Shrinks the text size so [s] is at most [maxW] wide. */
    private fun fitText(s: String, maxW: Float) {
        val tw = textPaint.measureText(s)
        if (tw > maxW) textPaint.textSize *= maxW / tw
    }

    override fun onGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_SCROLL && ev.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            // Clockwise reports a negative scroll axis value: negate so clockwise is louder.
            val points = crown.add(-ev.getAxisValue(MotionEvent.AXIS_SCROLL) * scrollFactor)
            listener?.onInput()
            if (points != 0) listener?.onCrown(points)
            return true
        }
        return super.onGenericMotionEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                listener?.onInput()
                val l = listener ?: return true
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > width * Tunables.SWIPE_MIN && abs(dx) > abs(dy)) {
                    l.onPick(if (dx < 0) 1 else -1)
                } else if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    // A drag that is not a horizontal swipe: ignore rather than guess a tap.
                } else if (state.count > 1 && downY < height * Tunables.NAME_BAND) {
                    l.onPick(1)
                } else if (state.message != null) {
                    l.onRetry()
                } else if (abs(ev.x - width / 2f) < width / 2f * Tunables.MUTE_ZONE) {
                    l.onMute()
                } else if (ev.x < width / 2f) {
                    l.onMinus()
                } else {
                    l.onPlus()
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
