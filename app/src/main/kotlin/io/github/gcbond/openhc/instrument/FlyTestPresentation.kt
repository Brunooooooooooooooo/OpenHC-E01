package io.github.gcbond.openhc.instrument

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Display
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import io.github.gcbond.openhc.platform.log.Log

/**
 * 诊断用的仪表测试画面：一块亮色的色块加一行字，挂在仪表那块屏上。没有投屏也能看仪表到底翻没翻页。
 *
 * 2026-12-01 实车：诊断页七个仪表指令都按了，指令都「发出去了」，仪表没反应——但那时没有投屏，仪表那块屏上什么都没画，
 * 翻页成功也只是掀开一层空的。所以先画这块色块，再按「飞到仪表」：仪表上出现色块 = 翻页、显示屏、窗口三样都通了；
 * 不出现再看 Extraservice 的日志（[FlyTraceCapture]）分清是页没翻还是窗口没挂上。
 *
 * 安卓 5.1 的 `Presentation` 没有 `onCreate`（6.0 才加），初始化放在构造函数里做（见 [FlyClusterPresentation] 的同一条教训）。
 */
internal class FlyTestPresentation(context: Context, display: Display) : Presentation(context, display) {

    private val label = TextView(context.applicationContext).apply {
        setTextSize(34f)
        setTextColor(Color.BLACK)
        gravity = Gravity.CENTER
    }

    init {
        val root = LinearLayout(context.applicationContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(0x00, 0xE6, 0x76))
            addView(label)
        }
        setContentView(root)
        window?.let { w ->
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        }
        Log.i(TAG, "fly.test 仪表测试画面挂上了（displayId=${display.displayId} ${display.width}x${display.height}）")
    }

    /** 每秒改一次文字：仪表上数字在跳，说明这块屏真的在刷新。 */
    fun tick(n: Int) {
        label.text = "E01Link 仪表测试\n第 $n 秒\n看到这块说明仪表翻页成功"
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
