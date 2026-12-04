package io.github.gcbond.openhc.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.audio.AudioChannelLive
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.audio.AudioPreviewLog
import io.github.gcbond.openhc.audio.CarStreamNames
import io.github.gcbond.openhc.platform.media.AudioPreview
import io.github.gcbond.openhc.platform.media.AudioStreamChoice
import io.github.gcbond.openhc.platform.media.AudioUsage

/**
 * 设置页「声道测试」：音乐、导航各放到车机的哪个声道（安卓老式流类型号），每个号都能当场试听，选完当场生效
 * （正在投屏的话下一包声音就按新声道放，不用重连）。和 DiPlay 的导航声道设置是一个意思。
 *
 * 号和名字见 [CarStreamNames]。车机上按号建音轨多半都建得成，建成不代表车机认了这个号，所以每个号都靠「试听」用耳朵定。
 *
 * 版式（2026-12-04）：顶栏同设置页、诊断页；两块声道各一张圆角卡片（标题 → 两行等宽的声道按钮 → 「试听」和当前值），
 * 下面是「压低音乐」开关卡，最后一张「说明」放长文字。原来两段长说明顶在最上面，把按钮挤到屏幕底下。
 */
internal object AudioChannelScreen {

    fun build(context: Context, wide: Boolean, dp: (Int) -> Int, onBack: () -> Unit): View {
        val prefs = AudioPreferences(context)
        val selected = HashMap<AudioUsage, Int>()
        selected[AudioUsage.MEDIA] = prefs.playbackTuning().mediaStream
        selected[AudioUsage.NAVIGATION] = prefs.playbackTuning().navigationStream

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Skin.PAGE)
        }
        // 和设置页、诊断页同一个顶栏：左边标题和一行说明，右边「返回」。
        val title = Skin.label(context, "声道测试", Skin.TEXT, if (wide) 22f else 20f, bold = true)
        val back = Button(context).apply {
            text = "返回"
            setOnClickListener { onBack() }
        }
        Skin.button(back, Skin.Style.SECONDARY, if (wide) 16f else 14f, 44)
        root.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(28), dp(16), dp(28), dp(12))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(title)
                    addView(Skin.label(context, "每一路声音放到车机的哪个声道，选完当场生效，再点「试听」听一下", Skin.TEXT_3, if (wide) 13f else 12f))
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(back)
            },
        )
        val scroll = ScrollView(context)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), 0, dp(28), dp(24))
        }
        scroll.addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        for (usage in listOf(AudioUsage.MEDIA, AudioUsage.NAVIGATION)) {
            body.addView(section(context, wide, dp, prefs, usage, selected))
        }

        // 「压低音乐」开关：一行说明 + 一个选项按钮（开着 = 蓝描边白字）。
        val duck = Button(context)
        val duckRefresh = {
            val on = prefs.navDuckMedia
            duck.text = if (on) "导航出声时压低音乐：开" else "导航出声时压低音乐：关"
            Skin.choose(duck, on)
            Unit
        }
        Skin.button(duck, Skin.Style.CHOICE, if (wide) 15f else 13f, 44)
        duck.setOnClickListener {
            prefs.navDuckMedia = !prefs.navDuckMedia
            duckRefresh()
            AudioChannelLive.duckChanged()
        }
        duckRefresh()
        body.addView(card(context, dp).apply {
            addView(heading(context, wide, "导航出声时压低音乐"))
            addView(text(context, wide, dp,
                "导航一出声我们把音乐压到三成：车机不给同一个应用里的第二个声音焦点，导航出声时这个压低只能我们自己做。" +
                    "手机播报导航时可能已经自己把音乐压低了，那就关掉，免得压两遍。改完当场生效。"))
            addView(duck, LinearLayout.LayoutParams(if (wide) dp(260) else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })

        body.addView(card(context, dp).apply {
            addView(heading(context, wide, "说明"))
            addView(text(context, wide, dp,
                "号和名字来自 E01 平台的声道表（本车没核过）：3 是媒体，9 是系统语音，10 是导航播报（DiPlay 在这台车上用的），" +
                    "5 是通知不是音乐。通话和蓝牙 SCO 不给选，放上去通话时会被改道到原车蓝牙、没声。"))
            addView(text(context, wide, dp,
                "测法：先不投屏，把导航那行每个号都试听一遍记下哪些响；再投屏放音乐，导航逐个切到响的号，放一句导航，" +
                    "看导航有没有声、音乐有没有被压低、压低是车机自己做的还是我们做的。试听响、真导航不响，问题就不在声道。"))
        })
        return root
    }

    private fun card(context: Context, dp: (Int) -> Int): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(16), dp(20), dp(18))
        Skin.card(this)
    }

    private fun heading(context: Context, wide: Boolean, text: String): TextView =
        Skin.label(context, text, Skin.TEXT, if (wide) 18f else 16f, bold = true).apply { setPadding(0, 0, 0, 12) }

    private fun section(
        context: Context,
        wide: Boolean,
        dp: (Int) -> Int,
        prefs: AudioPreferences,
        usage: AudioUsage,
        selected: MutableMap<AudioUsage, Int>,
    ): View {
        val block = card(context, dp).apply {
            // 卡片之间留一点，第一张贴着顶栏下面。
            setPadding(dp(20), dp(10), dp(20), dp(18))
        }
        val title = when (usage) {
            AudioUsage.MEDIA -> "音乐声道"
            else -> "导航声道"
        }
        val status = text(context, wide, dp, "")
        // 声道按钮排成等宽的几行（宽屏一行 6 个、窄屏一行 4 个）。原来是 GridLayout 按权重分宽，安卓 5.1 上不分配，
        // 一直靠系统按钮自己的最小宽度撑着；换成这里的样式后最小宽度没了，整排就缩成一个小方块（2026-12-04 模拟器）。
        val perRow = if (wide) 6 else 4
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val buttons = ArrayList<Button>()
        val current: () -> Int = { selected[usage] ?: AudioStreamChoice.AUTO }
        val refresh = {
            val now = current()
            status.text = "当前：${CarStreamNames.label(now)}" + if (now == AudioStreamChoice.AUTO) "（媒体和导航都放 3 号）" else ""
            for (button in buttons) {
                val stream = button.tag as Int
                button.text = CarStreamNames.label(stream)
                Skin.choose(button, stream == now)
            }
            Unit
        }
        var line: LinearLayout? = null
        for ((index, stream) in CarStreamNames.choices.withIndex()) {
            val inRow = index % perRow
            if (inRow == 0) {
                line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                grid.addView(line!!)
                }
            val button = Button(context).apply {
                tag = stream
                setOnClickListener {
                    if (usage == AudioUsage.MEDIA) prefs.mediaStream = stream else prefs.navigationStream = stream
                    selected[usage] = stream
                    refresh()
                    AudioChannelLive.changed(usage)
                }
            }
            Skin.button(button, Skin.Style.CHOICE, if (wide) 15f else 13f, 44)
            button.setPadding(dp(4), 0, dp(4), 0)
            buttons += button
            line!!.addView(
                button,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (inRow > 0) leftMargin = dp(6)
                    topMargin = dp(6)
                },
            )
        }
        val preview = Button(context)
        preview.text = "试听"
        Skin.button(preview, Skin.Style.SECONDARY, if (wide) 15f else 13f, 44)
        preview.setOnClickListener {
            val stream = current()
            preview.isEnabled = false
            status.text = "正在用 ${CarStreamNames.label(stream)} 放提示音…"
            AudioPreview.play(usage, stream, prefs.playbackTuning().lowLatency) { result ->
                AudioPreviewLog.record(usage, result)
                preview.post {
                    refresh()
                    status.text = status.text.toString() + "\n${CarStreamNames.label(stream)}：" +
                        if (result.error != null) "没放出来（${result.error}）"
                        else if (result.streamRejected) "车机不认这个号，改按用途放了（${result.route}）"
                        else "已写进音轨（${result.route}）；响没响、跟哪个旋钮要你听"
                    preview.isEnabled = true
                }
            }
        }
        block.addView(heading(context, wide, title))
        block.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        block.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, 0)
                addView(preview, LinearLayout.LayoutParams(dp(120), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(14) })
            },
        )
        refresh()
        return block
    }

    private fun text(context: Context, wide: Boolean, dp: (Int) -> Int, content: String): TextView = TextView(context).apply {
        text = content
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (wide) 14f else 13f)
        setTextColor(Skin.TEXT_2)
        setPadding(0, 0, 0, dp(8))
        setLineSpacing(0f, 1.15f)
    }
}
