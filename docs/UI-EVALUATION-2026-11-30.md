# 界面评估：DiPlay-Geely-E01 做了什么、E01Link 借鉴什么

> 2026-11-30。起因是「DiPlay 里有界面优化，什么字体百分比之类的，评估一下，下个版本也做」。
> 结论先说：**DiPlay 自己的车机界面没有字体百分比**，那个百分比是投屏画面的；而对应的东西 OpenHC 上游本来就有，只是 E01 版
> 把入口弄丢了。0.2.21 先做五条便宜的，日夜配色等实车信号确认后再做。

## 1. DiPlay 的「百分比」是什么

DiPlay 的车机界面和 E01Link 一样：代码建 View、尺寸写死 dp、字号写死 sp（12～30），没有任何缩放机制。
百分比有三个，全都作用在 iPhone 渲染出来的 CarPlay 画面上，不碰车机自己的界面：

| 设置 | 档位 | 做法 | 存储键 |
|---|---|---|---|
| CarPlay 界面缩放 | 75 / 85 / 100 / 115 | 向 iPhone 申报一张更大的画布，控件相对变小 | `ui_scale_percent` |
| 分辨率 | 100 / 80 / 60% | 降分辨率换流畅度 | `display_scale_tenths` |
| 物理宽度 | 按毫米选 | 告诉 iPhone 屏幕多大 | `display_width_physical_mm` |

代码：`shared/.../airplay/CarPlayUiScale.kt`、`CarPlayDisplayScale.kt`（DiPlay 仓库）。

**E01Link 的对应物**：上游 OpenHC 0.2.2 就有「界面大小：标准 / 85% / 75% / 65%」，做法是声明给手机的 DPI 按百分比缩小
（`DisplayPlan.resolve`）。E01 版重写设置页时入口丢了，代码一直在，所以一直是 100%。0.2.21 把入口加回来。
鸿蒙的 HiCar 认不认这个 DPI、75% / 65% 排版对不对，要实车看（上游的提示语也写着「还没在车上试过」）。

## 2. DiPlay 另外做了什么

- **座舱式首页**：左边一列 Dock（首页、音频、设置、回车机桌面、退出），中间状态大卡片，右边快捷开关；有线 / 无线第一次要显式选。
- **全屏设置页**：左侧 Tab（连接、音频、显示、车机治理、系统、实验性），右侧滚动。车主原话：「点设置还要回主页再拉出来，还不如铺满」。
- **三套皮肤 + 日夜自动跟车机**：晨曦白、晴空蓝、暗夜；「跟车机」是跟系统 `uiMode` 的夜间标志。
- **按压反馈**：水波纹。理由是车里没有震动马达，手指不知道点没点中。
- **触控尺寸**：最小 44dp，常用 48～60dp；退出要 3 秒内点两次；断开按钮点完禁用 1.2 秒。
- **投屏内快捷条**：投屏中从边上呼出，不用退回车机界面。
- **性能埋点**：整页重建、每秒刷新各记 p50 / p95。

要注意的一点：**DiPlay 的座舱界面自己也没上过车**。它的发行说明写的是「模拟器截图验证，没有实车长时间驾驶验证」，
也没有记录「百分之多少在 E01 上正合适」。借鉴的是做法，不是现成结论。

## 3. E01Link 现状短板（2026-11-30 盘的，都是代码事实）

- 只有宽屏首页的主按钮设了 56dp 高；设置页开关、「返回」、诊断页顶栏都是系统默认大小；「仪表」按钮 14sp、按内容自适应，是全应用最小的，还叠在画面上。
- 车机界面没有缩放，字号全写死，只有宽 / 窄两档；`uiScalePercent`、`fps` 没有入口。
- 「U 盘弹窗」（root 改系统设置）、「恢复 USB 口」、「停止」都是点一下直接执行。
- 每 500 毫秒无条件重写一遍横幅的文字、颜色、背景；等扫码时每次状态变化都重新生成二维码位图。
- E01 自己加的约 200 处文案写死在 Kotlin 里，没有截断处理，长提示全靠换行。
- 没有自定义 style，颜色全硬编码；没有日夜间；没有加载态和动画。

## 4. 日夜信号：这台车是怎么给的

用户提示「导航文件里有个 xml 读大灯状态」。查下来不是导航的配置，是整条 ECARX / Neusoft 适配链路，源头是**位置灯（示宽灯）**：

| 环节 | 证据（嘉际 VF11 固件 `system.new_`，boot.oat 内嵌 dex；本车 SX12QJ 待确认） |
|---|---|
| 推送 | 框架类 `com.neusoft.alfus.RpcManager.getInstance().registerListener(0x71c, 0xe, listener)`；`OnRpcListener.onCallback(int, byte[])` 里 `bytes[1]`：0 = 白天，1 = 夜间 |
| 查询 | `RpcManager.getMessage(0x759, 25 字节且首字节 = 2)`，返回 `byte[9]`：0 = 白天，1 = 夜间（`DeviceBean.getDayNight`，日志里函数名 `getPositionLightSts`） |
| 谁在用 | 原厂桌面 `XCLauncher3`（`checkNightMode` / `launcher.night_mode`）、`XCThemeManager`、`XCStateService`（`DAYNIGHT_STATUS_DAY/NIGHT`）、导航（日志 `isHeadLampsOn`、`calculateDayNightMode`） |

**重要**：系统的 `uiMode`（`UI_MODE_NIGHT_YES`）在这台车上**不跟大灯**——固件里没有任何组件调 `UiModeManager.setNightMode`，
原厂应用要么走这条 RPC，要么自己存开关。所以不能按「跟系统 uiMode」做日夜，DiPlay 那样做在这台车上不会生效。

`RpcManager` 是 public 类、`OnRpcListener` 是接口，应用用反射就能订阅。0.2.21 先把它接进诊断（订阅 + 查当前值 + 日志），
实车确认本车通不通，再决定界面怎么跟。

## 5. 决定

### 0.2.21 做（成本低、和实车验证不冲突）

1. **恢复「界面大小」设置**（标准 / 85% / 75% / 65%，下次连接生效），顺带恢复上游的「画面流畅度」（自动 / 30 / 60）。
2. **按压反馈**：所有按钮套一层半透明白的水波纹（`ui/Touch.kt`，安卓 5.1 原生 `RippleDrawable`，不依赖 AndroidX）。
3. **统一最小点击尺寸**（48dp 高、64dp 宽，原来更大的不动）；「仪表」按钮加大到 48×110dp，5 秒不碰淡到 25%，碰一下画面亮回来。
4. **轮询只在变了的时候重画**横幅；二维码只在内容变了才重新生成，不显示时释放位图。
5. **「U 盘弹窗」二次确认**（它是 root 改车机系统设置）。

### 等实车确认后再做

- **界面跟大灯换配色**：信号链路已查清（第 4 节），0.2.21 先验证本车通不通。通了下个版本做「跟车机 / 深色 / 浅色」三选一，
  把 MainActivity 里硬编码的十来处颜色收成一套色板（DiPlay 的 `CockpitTheme` 那种做法，不照搬三套皮肤）。
- **投屏内快捷条**：价值大（飞屏、回车机桌面、退出都不用退投屏），等仪表飞屏实车过了再做；「仪表」按钮是它的雏形。

### 不做

- 座舱式首页、全屏 Tab 设置页：设置项撑不起来。
- 三套皮肤、多语言：没必要。
- 车机界面自己的字体百分比：只有一个已知屏幕，DiPlay 也没做。CHANGELOG 里从没记过「字太小」这类实车反馈，有再说。

## 6. 参考

- DiPlay 设计文档（DiPlay 仓库 `docs/`）：`superpowers/specs/2026-10-17-ui-redesign-design.md`、`UI-REVIEW-2026-10-18.md`、
  `superpowers/plans/2026-10-19-cockpit-ui-and-thread-safety-plan.md`、`PERF-INSTRUMENTATION.md`。
- 日夜信号的反汇编产物：`%TEMP%\openhc-apiaudit\smali_fw18\com\neusoft\alfus\RpcManager*.smali`、
  `smali_fw19\com\ecarx\xui\adaptapi\device\specific\DayNightModeReceiver*.smali`、`DeviceBean.smali`（`getDayNight`）。
