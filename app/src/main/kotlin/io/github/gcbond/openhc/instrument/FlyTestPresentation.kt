package io.github.gcbond.openhc.instrument

import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Bundle
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.github.gcbond.openhc.platform.log.Log

/**
 * 仪表测试画面：整屏绿底 + 一行字，每秒改一次字。
 *
 * 12-01 傍晚实车改用 SurfaceView 画：之前是普通 View 画背景，17:53 那次翻页明明成了（Extraservice 记了 `setInfo = [74, 1, …]`），仪表上却没看到色块。
 * DiPlay 在同一块屏上是用 SurfaceView 把画面送出去的、实车能显示，这里就照它来：SurfaceView + lockCanvas 直接画，
 * 和 DiPlay 走同一条 SurfaceFlinger 的路。
 *
 * 安卓 5.1 的 `Presentation` 没有 `onCreate`（6.0 才加），初始化放在构造函数里做（见 [FlyClusterPresentation] 的同一条教训）。
 */
internal class FlyTestPresentation(context: Context, display: Display) : Presentation(context, display) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 40f
        textAlign = Paint.Align.CENTER
    }
    private var holder: SurfaceHolder? = null
    private var seconds = 0

    init {
        val root = android.widget.FrameLayout(context.applicationContext)
        val surfaceView = SurfaceView(context.applicationContext)
        surfaceView.holder.setFormat(PixelFormat.RGBX_8888)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                holder = h
                paintCard()
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) = paintCard()

            override fun surfaceDestroyed(h: SurfaceHolder) {
                if (holder === h) holder = null
            }
        })
        root.addView(surfaceView, android.widget.FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        window?.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        Log.i(TAG, "fly.test 仪表测试画面挂上了（displayId=${display.displayId} ${display.width}x${display.height}，SurfaceView）")
    }

    /** 每秒改一次文字：仪表上数字在跳，说明这块屏真的在刷新。 */
    fun tick(n: Int) {
        seconds = n
        paintCard()
    }

    private fun paintCard() {
        val h = holder ?: return
        val canvas: Canvas = try {
            h.lockCanvas()
        } catch (e: RuntimeException) {
            Log.w(TAG, "fly.test 测试画面 lockCanvas 失败 ${e.javaClass.simpleName}")
            return
        } ?: return
        try {
            canvas.drawColor(Color.rgb(0x00, 0xE6, 0x76))
            val cx = canvas.width / 2f
            val cy = canvas.height / 2f
            paint.textSize = canvas.height / 14f
            val lines = arrayOf("E01Link 仪表测试", "第 $seconds 秒", "看到这块说明仪表翻页成功")
            lines.forEachIndexed { i, line -> canvas.drawText(line, cx, cy + (i - lines.size / 2f + 0.4f) * paint.textSize * 1.3f, paint) }
        } finally {
            try {
                h.unlockCanvasAndPost(canvas)
            } catch (_: RuntimeException) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 安卓 5.1 的 Presentation 没有 onCreate；真有（6.0+）也只是走父类。
        try {
            super.onCreate(savedInstanceState)
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val TAG = "OpenHC-Fly"
    }
}
