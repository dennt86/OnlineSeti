package app.qthrone.mobile.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.graphics.ColorUtils
import kotlin.math.*

internal class PowerOrbit(context: Context) : View(context) {
    enum class Mode(val color: Int, val period: Long) {
        OFF(0xff7496b6.toInt(), 0), START(0xffffce59.toInt(), 1400),
        RECOVER(0xffff983f.toInt(), 1800), ON(0xff42eda1.toInt(), 3400),
        WDTT(0xff26f4e3.toInt(), 4100), MRTT(0xffb899ff.toInt(), 5200),
        FAILED(0xffff6573.toInt(), 0)
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbit = RectF()
    private var phase = .88f
    private var glow: Shader? = null
    private var disc: Shader? = null
    private var rim: Shader? = null
    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedFraction; invalidate() }
    }
    var mode = Mode.OFF
        set(value) {
            if (field == value) return
            field = value
            glow = null
            syncMotion()
            invalidate()
        }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) syncMotion() else animator.cancel()
    }

    private fun syncMotion() {
        animator.cancel()
        if (isShown && windowVisibility == VISIBLE && mode.period > 0) {
            animator.duration = mode.period
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        if (r <= 0f) return
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(r / 100f, r / 100f)
        val c = mode.color
        val wave = (.5 + .5 * sin(phase * 2 * PI)).toFloat()
        val off = mode == Mode.OFF
        if (glow == null) {
            glow = RadialGradient(0f, 0f, 100f, intArrayOf(c, ColorUtils.setAlphaComponent(c, 95),
                ColorUtils.setAlphaComponent(c, 0)), floatArrayOf(0f, .62f, 1f), Shader.TileMode.CLAMP)
            val base = ColorUtils.blendARGB(c, Color.rgb(0, 9, 28), if (off) .75f else .68f)
            disc = RadialGradient(-23f,-54f,122f,
                intArrayOf(ColorUtils.blendARGB(c,Color.WHITE,.23f),ColorUtils.blendARGB(c,base,.54f),
                    base,ColorUtils.blendARGB(base,c,.38f)),
                floatArrayOf(0f,.26f,.71f,1f), Shader.TileMode.CLAMP)
            rim = RadialGradient(0f,0f,65f,intArrayOf(Color.TRANSPARENT,
                ColorUtils.setAlphaComponent(c, 35), ColorUtils.setAlphaComponent(c, 164)),
                floatArrayOf(.65f,.91f,1f),Shader.TileMode.CLAMP)
        }
        paint.style = Paint.Style.FILL
        paint.shader = glow
        paint.alpha = when (mode) {
            Mode.OFF -> 45
            Mode.RECOVER -> (45 + 210 * wave).toInt()
            Mode.ON -> (130 + 110 * wave).toInt()
            else -> 215
        }
        canvas.drawCircle(0f,0f,100f,paint)
        paint.shader = disc
        paint.alpha = 255
        canvas.drawCircle(0f,0f,65f,paint)
        if (!off) {
            paint.shader = rim
            canvas.drawCircle(0f,0f,65f,paint)
        }
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = c
        if (!off) {
            paint.strokeWidth = 5f
            paint.alpha = 42
            canvas.drawCircle(0f,0f,65f,paint)
            paint.color = ColorUtils.blendARGB(c, Color.WHITE, .48f)
        }
        paint.strokeWidth = 1.65f
        canvas.drawCircle(0f,0f,65f,paint)
        paint.color = c
        paint.strokeWidth = .52f
        paint.alpha = if (off) 45 else 142
        canvas.drawCircle(0f,0f,81f,paint)
        paint.alpha = if (off) 30 else 65
        canvas.drawCircle(0f,0f,94f,paint)
        fun comet(radius: Float, angle: Float) {
            canvas.save()
            canvas.rotate(angle)
            orbit.set(-radius,-radius,radius,radius)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f
            for (i in 0..21) {
                paint.color = ColorUtils.setAlphaComponent(c, 245 - i * 11)
                canvas.drawArc(orbit, -4f * (i+1), 4f, false, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = ColorUtils.setAlphaComponent(c, 65)
            canvas.drawCircle(radius,0f,7f,paint)
            paint.color = Color.WHITE
            canvas.drawCircle(radius,0f,3.3f,paint)
            canvas.restore()
        }
        when (mode) {
            Mode.START, Mode.WDTT -> comet(81f,360f*phase)
            Mode.MRTT -> { comet(81f,360f*phase); comet(94f,180f-360f*phase) }
            else -> Unit
        }
    }
}

internal class RateChart(context: Context) : View(context) {
    private val samples = FloatArray(42)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.4f
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    fun sample(rate: Long?) {
        if (rate == null) samples.fill(0f) else {
            samples.copyInto(samples, 0, 1)
            samples[samples.lastIndex] = rate.toFloat()
        }
        invalidate()
    }
    override fun onDraw(canvas: Canvas) {
        val peak = samples.maxOrNull() ?: return
        if (peak <= 0f) return
        line.color = MobilePalette.accent(context)
        path.reset()
        samples.forEachIndexed { index, rate ->
            val x = width * index.toFloat() / samples.lastIndex
            val y = height * (.90f - .8f * rate / peak)
            if (index == 0) path.moveTo(x,y) else path.lineTo(x,y)
        }
        canvas.drawPath(path,line)
    }
}
