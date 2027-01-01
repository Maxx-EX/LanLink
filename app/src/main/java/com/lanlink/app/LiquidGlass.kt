package com.lanlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.widget.FrameLayout
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 液态玻璃（Liquid Glass）
 *
 * 关键点：模糊完全由 native 的 box blur（glass.c）算出来，不依赖 RenderEffect(31+)
 * 或 AGSL(33+)，所以 Android 7/8/9 上看到的也是"真模糊"的玻璃，而不是半透明色块。
 * 玻璃面板从一张预先模糊好的背景图里按自身位置裁切，再叠高光和描边。
 */
object LiquidScene {

    // 白天：淡蓝 → 淡紫；夜间：深蓝 → 深紫
    fun palette(night: Boolean): IntArray = if (night) {
        intArrayOf(
            0xFF0B1020.toInt(), 0xFF111A33.toInt(),
            0xFF1F3A6E.toInt(), 0xFF4B2A6B.toInt(), 0xFF1D6A7A.toInt()
        )
    } else {
        intArrayOf(
            0xFFEFF4FF.toInt(), 0xFFF7F1FF.toInt(),
            0xFF7FB2FF.toInt(), 0xFFB08CFF.toInt(), 0xFF6BD8E8.toInt()
        )
    }

    /** 在任意尺寸的画布上画同一套背景，背景 View 和玻璃采样图共用，保证对得上 */
    fun draw(c: Canvas, w: Float, h: Float, night: Boolean, phase: Float) {
        val p = palette(night)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        bg.shader = LinearGradient(
            0f, 0f, w, h,
            intArrayOf(p[0], p[1]),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w, h, bg)

        val blob = Paint(Paint.ANTI_ALIAS_FLAG)
        // 三个大色斑，位置随时间缓慢绕圈 → 玻璃里透出来的颜色也在流动
        blobAt(c, blob, p[2], w * 0.18f + cos(phase) * w * 0.06f,
            h * 0.16f + sin(phase) * h * 0.04f, max(w, h) * 0.42f,
            if (night) 150 else 140)
        blobAt(c, blob, p[3], w * 0.92f - cos(phase + 1.6f) * w * 0.07f,
            h * 0.30f + cos(phase * 0.8f) * h * 0.05f, max(w, h) * 0.38f,
            if (night) 130 else 120)
        blobAt(c, blob, p[4], w * 0.62f + sin(phase * 1.3f) * w * 0.06f,
            h * 0.88f + cos(phase * 0.9f) * h * 0.04f, max(w, h) * 0.44f,
            if (night) 110 else 100)
    }

    private fun blobAt(c: Canvas, paint: Paint, color: Int, cx: Float, cy: Float, r: Float, alpha: Int) {
        val inner = (color and 0x00FFFFFF) or (alpha shl 24)
        val outer = color and 0x00FFFFFF
        paint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(inner, outer),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r, paint)
    }
}

/** 全屏背景：随时间缓慢起伏的液态渐变 */
class LiquidBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var night: Boolean = false
        set(v) {
            field = v
            invalidate()
            Backdrop.invalidate()
        }

    private var phase = 0f
    private val paint by lazy { Paint(Paint.ANTI_ALIAS_FLAG) }

    fun setPhase(p: Float) {
        phase = p
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        LiquidScene.draw(canvas, width.toFloat(), height.toFloat(), night, phase)
    }
}

/** 预先算好的背景模糊图，玻璃面板从这里裁切 */
object Backdrop {

    /** 采样精度：1/4 分辨率足够，模糊后完全看不出来 */
    private const val SCALE = 4

    private var small: Bitmap? = null
    private var smallW = 0
    private var smallH = 0
    private var smallNight = false
    var phase = 0f
    /** 背景重算一次就加一，玻璃面板据此判断要不要重建 shader */
    var version = 0

    fun invalidate() {
        small = null
        version++
    }

    private fun ensure(w: Int, h: Int, night: Boolean) {
        if (w <= 0 || h <= 0) return
        if (small != null && smallW == w && smallH == h && smallNight == night) return
        val bw = max(8, w / SCALE)
        val bh = max(8, h / SCALE)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        LiquidScene.draw(c, bw.toFloat(), bh.toFloat(), night, phase)
        if (NativeBridge.available) {
            val px = IntArray(bw * bh)
            bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
            // 半径按 1/4 比例折算，视觉上约等于全屏 24dp 的毛玻璃
            NativeBridge.nativeBlur(px, bw, bh, max(6, bw / 26))
            bmp.setPixels(px, 0, bw, 0, 0, bw, bh)
        }
        small = bmp
        smallW = w
        smallH = h
        smallNight = night
    }

    /** 给玻璃面板用的 shader，按 view 在窗口里的位置做错位采样 */
    fun shaderFor(v: View, w: Int, h: Int, night: Boolean): BitmapShader? {
        ensure(v.rootView.width, v.rootView.height, night)
        val bmp = small ?: return null
        val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        val scale = bmp.width.toFloat() / max(1, v.rootView.width)
        val m = Matrix()
        m.setScale(scale, scale)
        // 玻璃里的内容比实际位置略放大一点，玻璃才有厚度感
        m.postTranslate(-loc[0] * scale * 0.94f, -loc[1] * scale * 0.94f)
        shader.setLocalMatrix(m)
        return shader
    }
}

/**
 * 玻璃面板：圆角裁剪 + 模糊背景采样 + 白色渐层 + 顶部高光 + 细描边
 */
class GlassPanel @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var radiusPx: Float = dp(26f)
    var tint: Int = 0x26FFFFFF
    var night: Boolean = false
        set(v) {
            field = v
            invalidate()
        }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val clip = Path()
    private val rect = RectF()

    private var shader: BitmapShader? = null
    private var shaderKey = ""

    init {
        setWillNotDraw(false)
        // 让子视图的圆角裁剪也生效
        outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        clipToOutline = true
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun buildClip() {
        clip.reset()
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        clip.addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        buildClip()
        sheen.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                if (night) 0x30FFFFFF else 0x8CFFFFFF.toInt(),
                if (night) 0x0DFFFFFF else 0x33FFFFFF,
                if (night) 0x14FFFFFF else 0x1AFFFFFF
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        canvas.save()
        canvas.clipPath(clip)

        val loc = IntArray(2)
        getLocationInWindow(loc)
        val key = "$w:$h:${loc[0]}:${loc[1]}:$night:${Backdrop.version}"
        if (key != shaderKey) {
            shader = Backdrop.shaderFor(this, w, h, night)
            shaderKey = key
        }
        val shader = shader
        if (shader != null) {
            fill.shader = shader
        } else {
            fill.shader = null
            fill.color = if (night) 0xFF141A2A.toInt() else 0xFFF2F5FF.toInt()
        }
        canvas.drawRect(rect, fill)

        // 玻璃本身的白色雾面 + 上亮下暗的光泽
        canvas.drawRect(rect, sheen)
        fill.shader = null
        fill.color = tint
        canvas.drawRect(rect, fill)
        canvas.restore()

        // 描边：左上偏亮、右下偏暗，做出玻璃边缘的厚度
        stroke.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(
                if (night) 0x59FFFFFF else 0xE6FFFFFF.toInt(),
                if (night) 0x1AFFFFFF else 0x66FFFFFF,
                if (night) 0x0DFFFFFF else 0x26FFFFFF
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(RectF(rect).apply { inset(0.5f, 0.5f) }, radiusPx, radiusPx, stroke)
        stroke.shader = null

        super.onDraw(canvas)
    }
}
