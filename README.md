# OpenHC — 吉利 E01 车机适配版

基于 [OpenHC](https://github.com/GGBondLab/OpenHC) v0.2.7（GPL-3.0），适配 **吉利 E01 车机**（亿咖通 E01，联发科 MT6735，GKUI19，Android 5.1 / API 22，ALFUS OS）。

E01 车机出厂阉割了 CarPlay、HiCar、CarLife，没有官方手机互联功能。这个分支让 E01 车机通过安装 APK 实现 **华为 HiCar 投屏**。

## 状态：测试中

- ✅ 编译通过，APK 可安装到 E01（minSdk 22）
- ✅ VPN 授权弹窗正常（修复了 `Display.getMode()` API 23 崩溃）
- 🔧 无线 HiCar 适配已完成代码，待实车验证
- ⏳ 有线 HiCar 待确认车机 USB 数据口（部分口仅充电）

## 跟上游 OpenHC 的区别

| 方面 | 上游 OpenHC | 本分支（E01 适配） |
|------|------------|-------------------|
| minSdk | 23（Android 6.0） | **22（Android 5.1）** |
| UI 框架 | Jetpack Compose | **传统 Views**（5.1 不支持 Compose） |
| WiFi 热点 | `startLocalOnlyHotspot`（API 26+） | **反射 `setWifiApEnabled` + ExtraUtilsService root 兜底** |
| 蓝牙地址 | 只读 `persist.sys.bt_addr` | **7 路全自动探测**（含 `mService` 反射、root 读 `/sys`） |
| Root | 不需要 | **ExtraUtilsService binder 后门**（ALFUS OS 厂商 root） |

## E01 适配内容

### API 22 兼容补丁

| 补丁 | 问题 | 修复 |
|------|------|------|
| `DisplayRefreshRate` | `Display.getMode()` 是 API 23，5.1 上 `NoSuchMethodError` 崩溃 | 加 `SDK_INT >= M` 守卫，走 `getRefreshRate()` 兜底 |
| `VideoDecoder` | `MediaCodec.setOutputSurface()` 是 API 23 | 加版本检查，5.1 上释放重建解码器 |
| `PcmTrack` | `AudioTrack.Builder()` 是 API 23 | 加老构造函数 fallback |
| 图标 | 矢量图（vector drawable）5.1 系统进程不渲染 | 替换为 PNG |

### 无线热点（E01 专属）

- **`E01RootShell.kt`**：ExtraUtilsService binder root 通道（照搬 [DiPlay-Geely-E01](https://github.com/MarioZero99/DiPlay-Geely-E01) 在星瑞 E01 上验证过的 `RootShellBridge`）
- **`LegacyHotspot.kt`**：反射 `setWifiApEnabled` 开热点 → 失败走 root `service call wifi` → MT6735 单射频互斥处理（先关 WiFi 再开 AP）
- **`LocalHotspot.kt`**：4 处补丁，将 legacy 路径集成到 OpenHC 原有热点状态机

### 蓝牙地址全自动探测

`BluetoothAddressProbe.kt` 按优先级依次尝试：

1. `BluetoothAdapter.mService.getAddress()` 反射（[LinkeZhang](https://github.com/LinkeZhang/OpenHC) 实测：某车机只有这条路读到真地址）
2. 16 个系统属性（含德赛西威 `persist.vehicle.bt.mac_addr`）
3. `Settings.Global` + `Settings.Secure` 的 `bluetooth_address`
4. `BluetoothAdapter.getAddress()`（5.1 上能读真实地址）
5. root 读 `/sys/class/bluetooth/hci0/address`
6. root 跑 `hcitool dev`

**车友不需要手填蓝牙地址**——程序自动探测。

## 致谢

- **[GGBondLab/OpenHC](https://github.com/GGBondLab/OpenHC)**：开源 HiCar 车机端，本分支的基础
- **[DiPlay-Geely-E01](https://github.com/MarioZero99/DiPlay-Geely-E01)**：星瑞 E01 CarPlay 适配，WiFi 热点和 root 方案照搬自此项目
- **[LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC)**：低版本安卓适配，蓝牙地址 `mService` 反射路径来自此项目的实测发现

## 构建

需要 JDK 17+ 和 Android SDK 36+：

```sh
./gradlew :app:assembleDebug
```

APK 在 `app/build/outputs/apk/debug/`。

连接参数文件 `openhc-identity.json` 不随源码发布（见上游说明）。

## 许可证

GPL-3.0-only（同上游）
