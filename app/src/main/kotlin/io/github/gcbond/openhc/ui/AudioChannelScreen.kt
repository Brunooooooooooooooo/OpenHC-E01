package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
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
 */
internal object AudioChannelScreen {

    fun build(context: Context, wide: Boolean, dp: (Int) -> Int, onBack: () -> Unit): View {
        val prefs = AudioPreferences(context)
        val selected = HashMap<AudioUsage, Int>()
        selected[AudioUsage.MEDIA] = prefs.playbackTuning().mediaStream
        selected[AudioUsage.NAVIGATION] = prefs.playbackTuning().navigationStream

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        val title = TextView(context).apply {
            text = "声道测试"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (wide) 26f else 20f)
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = Button(context).apply {
            text = "返回"
            setOnClickListener { onBack() }
        }
        root.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(24), dp(12), dp(24), dp(12))
                addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(16) })
            },
        )
        val scroll = ScrollView(context).apply {
            isFillViewport = true
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(24))
        }
        scroll.addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(text(context, wide,
            "每一路声音放到车机的哪个声道。选完当场生效，再点「试听」用同一个号放一段提示音：听有没有声、跟的是哪个音量旋钮。\n" +
                "号和名字来自 E01 平台的声道表（本车没核过）：3 是媒体，9 是系统语音，10 是导航播报（DiPlay 在这台车上用的），" +
                "5 是通知不是音乐。通话和蓝牙 SCO 不给选，放上去通话时会被改道到原车蓝牙、没声。", dp))
        body.addView(text(context, wide,
            "测法：先不投屏，把导航那行每个号都试听一遍记下哪些响；再投屏放音乐，导航逐个切到响的号，放一句导航，" +
                "看导航有没有声、音乐有没有被压低、压低是车机自己做的还是我们做的。试听响、真导航不响，问题就不在声道。", dp))

        for (usage in listOf(AudioUsage.MEDIA, AudioUsage.NAVIGATION)) {
            body.addView(section(context, wide, dp, prefs, usage, selected))
        }
        body.addView(text(context, wide,
            "压低音乐：导航一出声我们把音乐压到三成。车机不给同一个应用里的第二个声音焦点，导航出声时这个压低只能我们自己做；" +
                "手机播报导航时可能已经自己把音乐压低了，那就关掉下面这个，免得压两遍。改完当场生效。", dp))
        val duck = Button(context)
        val duckRefresh = {
            duck.text = (if (prefs.navDuckMedia) "● " else "") + (if (prefs.navDuckMedia) "导航出声时压低音乐：开" else "导航出声时压低音乐：关")
            Unit
        }
        duck.setOnClickListener {
            prefs.navDuckMedia = !prefs.navDuckMedia
            duckRefresh()
            AudioChannelLive.duckChanged()
        }
        duckRefresh()
        body.addView(duck, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return root
    }

    private fun section(
        context: Context,
        wide: Boolean,
        dp: (Int) -> Int,
        prefs: AudioPreferences,
        usage: AudioUsage,
        selected: MutableMap<AudioUsage, Int>,
    ): View {
        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18), 0, dp(6))
        }
        val heading = when (usage) {
            AudioUsage.MEDIA -> "音乐声道"
            else -> "导航声道"
        }
        val status = text(context, wide, "", dp)
        val grid = GridLayout(context).apply {
            columnCount = if (wide) 6 else 4
            useDefaultMargins = true
        }
        val buttons = ArrayList<Button>()
        val current: () -> Int = { selected[usage] ?: AudioStreamChoice.AUTO }
        val refresh = {
            val now = current()
            status.text = "当前：${CarStreamNames.label(now)}" + if (now == AudioStreamChoice.AUTO) "（媒体和导航都放 3 号）" else ""
            for (button in buttons) {
                val stream = button.tag as Int
                button.alpha = if (stream == now) 1f else 0.55f
                button.text = (if (stream == now) "● " else "") + CarStreamNames.label(stream)
            }
            Unit
        }
        for (stream in CarStreamNames.choices) {
            val button = Button(context).apply {
                tag = stream
                setOnClickListener {
                    if (usage == AudioUsage.MEDIA) prefs.mediaStream = stream else prefs.navigationStream = stream
                    selected[usage] = stream
                    refresh()
                    AudioChannelLive.changed(usage)
                }
            }
            buttons += button
            grid.addView(
                button,
                GridLayout.LayoutParams().apply {
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                },
            )
        }
        val preview = Button(context)
        preview.text = "试听"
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
        block.addView(text(context, true, heading, dp).apply { setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (wide) 20f else 17f) })
        block.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        block.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12) })
            },
        )
        refresh()
        return block
    }

    private fun text(context: Context, wide: Boolean, content: String, dp: (Int) -> Int): TextView = TextView(context).apply {
        text = content
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (wide) 15f else 13f)
        setTextColor(Color.DKGRAY)
        setPadding(0, dp(6), 0, dp(6))
    }
}
