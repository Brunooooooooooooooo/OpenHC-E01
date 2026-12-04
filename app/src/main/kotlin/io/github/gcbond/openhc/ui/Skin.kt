package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.TextView

/**
 * E01Link 界面的统一外观：配色、圆角卡片、按钮样式、字号。
 *
 * 车机屏是 1920×720 的长条（240dpi，= 1280×480dp；模拟器已调成同样 240dpi），参照 DiPlay-Geely-E01 在同一块屏上的用法：
 * 深色底、圆角卡片分区、每个区域一个主按钮、次要操作退成描边按钮、说明文字用小一号的灰色。
 * 2026-12-04 之前四个页面是各写各的：一排排通栏灰按钮、大小不一的白字、声道页还是白底，像凑出来的。
 *
 * 全是代码建界面（没有 XML），所有控件从这里取颜色和形状；窄屏（手机 / 竖屏车机）只是字号小一号，样式不变。
 * 按下反馈和最小点击尺寸仍由 [Touch.decorate] 在整棵树建好后统一加（它把这里的背景包进水波纹里）。
 */
internal object Skin {

    // ---- 配色（深色）
    const val PAGE = 0xFF14171B.toInt()
    const val CARD = 0xFF20242A.toInt()
    const val CARD_HI = 0xFF2A3038.toInt()
    const val LINE = 0xFF353C47.toInt()
    const val TEXT = 0xFFF2F5F8.toInt()
    const val TEXT_2 = 0xFFA3ADBA.toInt()
    const val TEXT_3 = 0xFF737E8C.toInt()
    const val ACCENT = 0xFF2F81F7.toInt()
    const val ON_ACCENT = 0xFFFFFFFF.toInt()
    const val OK = 0xFF3DD68C.toInt()
    const val WARN = 0xFFFFC53D.toInt()
    const val DANGER = 0xFFFF5F5F.toInt()

    /** 选中的选项、焦点中的东西：淡蓝底 + 蓝描边。 */
    private const val CHOSEN_FILL = 0x262F81F7
    private const val CLEAR = 0x00000000

    enum class Style {
        /** 实心蓝底白字：每个区域只有一个。 */
        PRIMARY,

        /** 卡片色的描边按钮：一般的操作。 */
        SECONDARY,

        /** 没有底的文字按钮：不常用的次要操作。 */
        GHOST,

        /** 红描边：「停止」、会断东西的操作。 */
        DANGER,

        /** 选项按钮：描边，选中变蓝（见 [choose]）。 */
        CHOICE,
    }

    fun dp(view: View, dp: Int): Int = (dp * view.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(view: View, fill: Int, radiusDp: Float, strokeDp: Int = 0, strokeColor: Int = LINE): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusDp * view.resources.displayMetrics.density
            if (strokeDp > 0) setStroke(dp(view, strokeDp), strokeColor)
        }

    /** 圆角卡片底（没有内边距，内边距各处自己定）。 */
    fun card(view: View) {
        view.background = rounded(view, CARD, 14f)
    }

    /** 一行文字。[bold] 用于标题。 */
    fun label(context: Context, text: CharSequence, color: Int, sp: Float, bold: Boolean = false, mono: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            typeface = when {
                mono -> Typeface.MONOSPACE
                bold -> Typeface.DEFAULT_BOLD
                else -> Typeface.DEFAULT
            }
        }

    /**
     * 按钮样式。去掉系统按钮的默认内边距和阴影，换成圆角底；高度固定 [heightDp]（手指在车里点，48dp 起）。
     * 字号不传时用 16sp。
     */
    fun button(button: Button, style: Style, sp: Float? = null, heightDp: Int = 48) {
        val (fill, stroke, textColor) = when (style) {
            Style.PRIMARY -> Triple(ACCENT, ACCENT, ON_ACCENT)
            Style.SECONDARY -> Triple(CARD_HI, LINE, TEXT)
            Style.GHOST -> Triple(CLEAR, CLEAR, TEXT_2)
            Style.DANGER -> Triple(0x1FFF5F5F, DANGER, DANGER)
            Style.CHOICE -> Triple(CLEAR, LINE, TEXT_2)
        }
        button.background = if (stroke == CLEAR && fill == CLEAR) {
            rounded(button, CLEAR, 10f)
        } else {
            rounded(button, fill, 10f, if (stroke == CLEAR) 0 else 1, stroke)
        }
        button.setTextColor(textColor)
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp ?: 16f)
        button.isAllCaps = false
        button.gravity = android.view.Gravity.CENTER
        val h = dp(button, heightDp)
        button.minHeight = h
        button.minimumHeight = h
        button.minWidth = 0
        button.minimumWidth = 0
        button.setPadding(dp(button, 18), 0, dp(button, 18), 0)
        // 系统按钮按状态换背景（按压变亮）；这里用扁平色，换了背景也就不会有系统那圈阴影。
        button.stateListAnimator = null
    }

    /**
     * 改一个按钮的底色和描边（选中 / 未选中切换用）。[Touch.decorate] 之后背景是水波纹，里面包着的还是这里画的圆角底，
     * 所以两种情况都改得到，水波纹不会丢。
     */
    fun paint(view: View, fill: Int, stroke: Int) {
        val content: Drawable? = (view.background as? RippleDrawable)?.getDrawable(0) ?: view.background
        if (content is GradientDrawable) {
            content.setColor(fill)
            if (stroke == CLEAR) content.setStroke(0, CLEAR) else content.setStroke(dp(view, 1), stroke)
        }
    }

    /** 选项按钮选中 / 不选中：选中是淡蓝底蓝描边白字，不选中是灰描边灰字。 */
    fun choose(button: Button, on: Boolean) {
        paint(button, if (on) CHOSEN_FILL else CLEAR, if (on) ACCENT else LINE)
        button.setTextColor(if (on) TEXT else TEXT_2)
    }

    /**
     * 右上角那类「当前值」胶囊：设置行右侧的「标准」「30 帧」「开」，偏灰的底、灰字。
     */
    fun valueChip(context: Context, value: CharSequence, sp: Float): TextView = label(context, value, TEXT_2, sp).apply {
        background = rounded(this, CARD_HI, 8f, 1, LINE)
        gravity = android.view.Gravity.CENTER
        minHeight = dp(this, 32)
        minWidth = dp(this, 72)
        setPadding(dp(this, 14), 0, dp(this, 14), 0)
    }

    /** 值胶囊：开 = 绿，关 = 灰。 */
    fun chipValue(view: TextView, value: CharSequence, on: Boolean? = null) {
        view.text = value
        when (on) {
            null -> {
                paint(view, CARD_HI, LINE)
                view.setTextColor(TEXT_2)
            }
            true -> {
                paint(view, 0x263DD68C, OK)
                view.setTextColor(OK)
            }
            false -> {
                paint(view, CARD_HI, LINE)
                view.setTextColor(TEXT_2)
            }
        }
    }
}
