package io.github.gcbond.openhc.instrument

import android.app.Presentation
import android.content.Context
import android.os.Bundle
import android.view.Display
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.gcbond.openhc.core.instrument.ClusterFlyLog
import io.github.gcbond.openhc.platform.log.Log

/**
 * 仪表那块屏上的一个窗口（移植自 DiPlay-Geely-E01 的 FlyClusterPresentation，GPL-3.0，提交 473fdc8）。
 *
 * 不可获焦、不可触摸：车主的手指属于中控，这里要是能获焦就会把它们抢走。Surface 一到手就交给控制器，
 * 窗口没了再收回去。
 */
internal class FlyClusterPresentation(
    context: Context,
    display: Display,
    private val onSurface: (Surface?) -> Unit,
) : Presentation(context, display) {

    /** 自己要关了：之后的 Surface 回调（关窗口时系统销毁 Surface）不算「仪表的屏没了」。 */
    var closing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        // 安卓 5.1 的 Presentation 没有 onCreate（那是 6.0 才加的，查过车机框架的 boot.oat）：直接 super 会 NoSuchMethodError。
        // 5.1 上 Dialog.onCreate 是空钩子，Presentation 的初始化在 onStart，所以没有就跳过。
        try {
            super.onCreate(savedInstanceState)
        } catch (missing: NoSuchMethodError) {
            Log.i(ClusterFlyLog.TAG, "fly.display Presentation.onCreate 这台车机没有（安卓 5.1），跳过")
        }
        window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        val root = FrameLayout(context)
        val surfaceView = SurfaceView(context)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (!closing) onSurface(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (!closing) onSurface(null)
            }
        })
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    override fun onDisplayRemoved() {
        // 系统把仪表这块屏收走了。
        closing = true
        onSurface(null)
        dismiss()
    }
}
