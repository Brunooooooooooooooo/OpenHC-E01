# 仪表飞屏（cluster fly）移植计划

> 状态：**0.2.20 已移植，待实车**（下面的「OpenHC 这边要动的地方」「步骤」是当初的计划，实际做法以 CHANGELOG 0.2.20 为准）。
> 实际和计划不同的两点：① 新增了纯 Kotlin 模块 `core:instrument`（不只是 `instrument/` 下的安卓代码）；② 画面不照
> DiPlay「飞屏时才把解码器换到纹理上」——HiCar 没法请求关键帧，E01 上换 Surface 必然重建解码器，所以改成设置开着时
> 整个会话都走 GL 镜像（`platform/media/ClusterMirror.kt`），飞屏只是多挂一个仪表窗口。
> 参考代码已整理到 `vendor/diplay-cluster-fly/`（见其中 `SOURCE.txt`），0.2.17 起每次导出的 USB 诊断里带一份「飞屏预检」。

## 1. DiPlay 的飞屏是什么

先说仪表自己的三种显示（车主 11-30 口述 + 汽车之家/易车的公开描述，一致）：

| 仪表状态 | 怎么进去 | 显示什么 |
|---|---|---|
| 普通 | 默认 | 转速/车速 + 右侧一个小区域 |
| 小区域 = 导航 | 车机导航开始播报（导航标志 + 1900 导航模式） | **车机自己那张地图**（高德）的路口/路线信息。方向盘键可在它和音乐卡片间切换 |
| 小区域 = 音乐卡片 | 有媒体在播（DiPlay 走 `XingruiInstrumentBridge` → IPKServer 推标题/歌手/封面） | 歌名、歌手、封面 |
| 全屏地图（飞屏） | 中控上**三指左滑** → Extraservice 写 1885 把地图层翻开 | 整块仪表都是地图；三指右滑退回小区域 |

「多块显示屏」的猜测对了一半：从安卓看，仪表是第二块屏（嘉际/星瑞上 `DisplayManager` 能列出 1920x720 的非默认屏，DiPlay 用 `Presentation` 在上面开窗口）；但小区域的卡片内容和页面切换是 Extraservice/MCU 自己管的，应用只能通过上面那几条广播/指令去请求，不能直接画。所以：
- **HiCar 能做到的**：全屏飞屏（把我们解码出来的画面画到仪表那块屏上）——和 DiPlay 一样；
- **HiCar 做不到的**：小区域显示**手机上的**地图——那是车机高德的地图层，手机画面进不去；
- **可以争取的**：音乐卡片，两条现成路：DiPlay 的 `XingruiInstrumentBridge`（IPKServer 双进程 IPC、CAN 31 字 GBK 限制）；
  衍生版 [OpenHC-4.4](https://github.com/ma452191078/OpenHC-4.4)（领克 CS11 / 安卓 4.4，11-30 仍在更新）走的是 ECARX 的
  `com.ecarx.dim_interaction`（绑定 DiServer，`IMediaDI`/`IAdapterDI` AIDL 已随源码带出），在 ECARX 车机上把媒体信息投到仪表——
  和 E01 是同一个亿咖通平台，优先试这条路。

另一个有用的旁证：懂车帝上有 E01 车主装第三方「HY」程序后，高德兼容版、网易云这种**普通应用**也能三指飞屏——说明三指广播这条路对非系统应用是通的。

DiPlay-Geely-E01（CarPlay）让司机**三指左滑**把中控画面推到仪表，**三指右滑**收回来。一个硬件解码器同时喂两块屏：
解码器输出到 `SurfaceTexture`，一个 GL 线程把这张纹理画到中控窗口和仪表窗口，不解两遍、不回读。
2026-11-24～26 的提交又加了「流一开始就预置」：导航标志、1900、1899、1887 在出流时就先写好，手势一到只剩翻页。

## 2. 依赖的车机接口（都是 E01 平台的 Neusoft 那套）

| 环节 | 怎么做 | 来源 |
|---|---|---|
| 导航开/关 | 广播 `AUTONAVI_STANDARD_BROADCAST_SEND` 给 `com.neusoft.extraservice/.receiver.AutoNaviReceiver`，`KEY_TYPE=10019`，`EXTRA_STATE` 8 开 / 9 关 | `ClusterFlySequencer` |
| 导航模式开/关 | `RpcService`（`com.neusoft.alfus.os.IRpcService`，transact 5）写 MCU：opcode **1900**（标记 1，1/0）+ opcode **1899**（IPKServer 导航状态 `[6,1]/[6,0]` + 一组 TBT 帧） | `ClusterFlyMcu` |
| 导航在前/在后 | 同一个 `RpcService`，opcode **1887**（标记 67，1 在前 / 0 在后） | `ClusterFlyMcu` |
| 翻页（关键） | **不能自己写 1885**。只能发三指广播 `com.neusoft.alfus.three_finger`（extra `direction`=`left`/`right`）给 `com.neusoft.extraservice/.receiver.ThreeFingerReceiver`，由 Extraservice 自己写 1885（标记 74，1 开 / 2 盖） | 11-24 起改为这样 |
| 仪表窗口 | `android.app.Presentation` 挂在非默认的那块显示屏上（嘉际上 1920x720），`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE` | `FlyClusterPresentation`、`chooseClusterDisplay` |

硬规矩：
- 两次 MCU 写之间至少 **1 s**（`MCU_GAP_MILLIS`），两次手势之间至少 1 s（`MIN_COMMAND_INTERVAL_MILLIS`），再快原车会丢。
- 关闭顺序不能错：先翻页回去，再关导航模式和标志，最后说导航在后。先把标志清了仪表会停在地图页、导航卡片还亮着。
- 倒车 / 雷达 / ECall 时原车会丢命令：开着的要记一笔「欠的关闭」，状态清了再补发。
- 页面是否真翻了，只有 Extraservice 的 logcat 能证明（`FlyTrace` 趁日志还在赶紧抓）。

## 3. OpenHC 这边要动的地方

| OpenHC 模块 | 现状 | 要做 |
|---|---|---|
| `instrument/`（新，纯 Kotlin） | 没有 | 把 `fly/` 下 14 个文件按包名改过来：`ClusterFlySession`（状态机）、`ClusterFlyGate`、`ClusterFlySequencer`、`ClusterFlyMcu`、`ClusterFlyLog`、`FlyOutputHandoff`、`FlyDisplay`、`ClusterFlyWarning`、`FlyTrace`。连同测试一起搬（`ClusterFlySessionTest` 等 12 个），上游用 JUnit 规则和我们一样 |
| `platform/media` 渲染 | `VideoDecoder` 直接配到 `ProjectionView` 的 `SurfaceView` | 引入 `FlyTextureMirror`：飞的时候解码器换到 `SurfaceTexture`，GL 线程画到两个窗口；收回来按 `FlyOutputHandoff` 的顺序还原。API 22 可用（`MediaCodec.configure(surface)` + GLES11Ext 扩展纹理） |
| `app/projection` | 单屏 | 仪表的 `Presentation`（`FlyClusterPresentation`）；仪表 Surface 出来 / 第一帧到 → 通知控制器 |
| `MainActivity` / `ProjectionView` 触摸 | 手机送来的多点触控直接转给画面 | **触发器要定**：见 §4 |
| 诊断 | — | 已经有「飞屏预检」（0.2.17）：三指接收器、`AutoNaviReceiver`、`RpcService`、显示屏清单。正式移植时把 `ClusterFlyLog` 的行并进导出 |
| 设置 | — | 一个开关（默认关），加「这块屏是仪表」的选择（多块副屏时） |

可以直接照搬、不用改的：`ClusterFlyMcu`（binder 层）、`ClusterFlySequencer` 的常量、`ClusterFlyGate`、`ClusterFlySession`、日志类。
要重写的：`ClusterFlyController` 的宿主接口（DiPlay 那边耦合 `CarPlayHostActivity`、`DiagLog`、`Extra 的日志读取`）。

## 4. 触发器（HiCar 和 CarPlay 不一样的地方）

DiPlay 的三指左滑来自 iPhone 的 CarPlay 触摸事件。OpenHC 收的是华为手机送的触控事件，格式不同，但也是多点触控。
三个候选，按优先级：

1. **三指左滑 / 右滑**（和 DiPlay 一致）：把 `ThreeFingerSwipeDetector`（纯算法，带测试）挂到 OpenHC 的触摸入口上。
   风险：鸿蒙 NEXT 自己可能吃掉三指手势（截屏/分屏），到不了 HiCar 应用。要实车抓一次触摸日志看三指有没有上来。
2. **屏幕上的按钮 / 侧栏**：最稳，一定可用；放一个「仪表」按钮在工具条上。
3. **方向盘键**：E01 的 vendor 按键范围只有 87/88/89 可截（OpenHC 已有），已被别的功能占着的话要再商量。

建议：先做 2 保底，再试 1，成了把按钮收进设置。

## 5. 风险与前提

- **本车固件未核对**：三指接收器、`AutoNaviReceiver`、1885/1887/1899/1900 都是在嘉际 VF11 固件（`SW0VF111030H5068.00033`）里确认的；本车是 SX12QJ（`SW0SX120418H5066.00010`）。0.2.17 导出里的「飞屏预检」就是为这个准备的——三指接收器、`RpcService`、仪表屏三样都在，再动手。
- **1885 只能经 Extraservice**：它的接收器有没有权限校验、会不会因为调用方不是系统应用而拒写，DiPlay 是系统应用签名的吗？OpenHC 是普通应用，这是第一个要在实车验证的点。
- **仪表显示屏**：嘉际是 1920x720 的副屏；本车仪表分辨率可能不同，`chooseClusterDisplay` 退回到“第一块非默认屏”。
- **MT6735 内存**：飞屏时 GL 线程多一份纹理（1920x720 约 5.5 MB），加上两个 Surface，总量不大，但要盯着 0.2.14 那套内存水位（E01 可用 26–33 MB）。
- **E01 的 SurfaceView 死循环**：MainActivity 已有“非投屏页面隐藏 SurfaceView”的补丁；仪表那块 SurfaceView 在 `CLOSING` 后必须立刻 `dismiss`，别留空转的。
- **许可**：DiPlay / xcertplay 是 GPL-3.0，OpenHC 也是 GPL-3.0，搬过来没问题；`docs/THIRD_PARTY_NOTICES.md` 里要加一条 DiPlay-Geely-E01 的致谢。

## 6. 步骤（链路通了以后）

1. 看一次导出里的「飞屏预检」，四样都在才继续；不在的话要本车固件（`Extraservice.apk` 至少要）。
2. 搬纯 Kotlin 层 + 测试（半天）：包名改成 `io.github.gcbond.openhc.core.instrument`，测试任务 `:core:instrument:test`。
3. 先只做「发指令」不做画面：调试页加四个按钮（开/关/前/后 + 翻页），实车按一遍，看仪表有没有反应、`ClusterFlyLog` 的行怎么写。**这一步验证 1885 广播对普通应用是否有效。**
4. 画面：`FlyTextureMirror` + `FlyOutputHandoff` + `Presentation`，设置里开关。
5. 触发器：按钮 → 三指。
6. 预置（11-24 的 `openPreArmed`）：最后再做，它依赖前两步的时序已经对了。

## 7. 参考文件索引

- 设计文档：`vendor/diplay-cluster-fly/docs/superpowers/`（`1885-direct-mcu-gate`、`cluster-presentation`、`texture-mirror`、`cluster-fly-implementation` 等）
- 集成样例：`vendor/diplay-cluster-fly/integration-c8d76e2..473fdc8.patch`（`sendFlyCommand` 是核心，第 225～290 行）
- 完整仓库：工作区 `_diplay-e01`，提交 `473fdc8`
