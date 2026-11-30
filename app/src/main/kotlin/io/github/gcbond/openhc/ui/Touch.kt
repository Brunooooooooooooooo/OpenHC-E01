package io.github.gcbond.openhc.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import kotlin.math.max

/**
 * 车机界面的触摸三件事（借鉴 DiPlay-Geely-E01 的 Pressable 和它的触控尺寸，Android 5.1 原生就能做）：
 *
 * - **按压反馈**：车里没有震动马达，手指不知道点没点中（DiPlay 的原话）。在按钮原有背景外面再包一层半透明白的水波纹，
 *   按下去有涟漪，样子不变。
 * - **最小点击尺寸**：手指在颠簸的车里点屏幕，目标太小就点不准。DiPlay 的线是 44dp 起、常用 48～60dp；这里统一给
 *   48dp 高、64dp 宽，原来更大的不动。
 * - **一次装饰**：[decorate] 递归走一遍控件树，只动 Button（和可点的 TextView）。界面是代码建的，没有 XML，
 *   所以在整棵树建好之后调一次就行。
 */
object Touch {
    private const val RIPPLE_COLOR = 0x40FFFFFF
    private const val MIN_HEIGHT_DP = 48
    private const val MIN_WIDTH_DP = 64

    /** 给一个按钮加按压反馈：保留原背景，外面套水波纹（裁在按钮范围内）。 */
    fun ripple(view: View) {
        val content = view.background
        val ripple = RippleDrawable(ColorStateList.valueOf(RIPPLE_COLOR), content, ColorDrawable(Color.WHITE))
        view.background = ripple
    }

    /** 最小点击尺寸：48dp 高、64dp 宽；原来更大的不动。最小尺寸是文字控件才有的属性，别的控件不动。 */
    fun minSize(view: View, heightDp: Int = MIN_HEIGHT_DP, widthDp: Int = MIN_WIDTH_DP) {
        val text = view as? TextView ?: return
        val density = view.resources.displayMetrics.density
        val height = (heightDp * density).toInt()
        val width = (widthDp * density).toInt()
        text.minHeight = max(text.minHeight, height)
        text.minWidth = max(text.minWidth, width)
    }

    /** 走一遍控件树：Button 加按压反馈和最小尺寸；可点的 TextView 只给最小尺寸（它的背景会变，不套水波纹）。 */
    fun decorate(root: View) {
        when (root) {
            is Button -> {
                ripple(root)
                minSize(root)
            }
            is TextView -> if (root.isClickable) minSize(root)
            is ViewGroup -> for (i in 0 until root.childCount) decorate(root.getChildAt(i))
        }
    }
}
