# OpenHC-E01

给 **吉利 E01 车机**（亿咖通 E01，MT6735，GKUI19，Android 5.1）安装华为 HiCar 投屏。

E01 出厂阉割了 CarPlay、HiCar、CarLife，没有官方手机互联功能。这个项目让 E01 车主通过安装 APK 实现华为手机 HiCar 投屏。

基于 [OpenHC](https://github.com/GGBondLab/OpenHC) v0.2.7（GPL-3.0）适配，借鉴了 [DiPlay-Geely-E01](https://github.com/MarioZero99/DiPlay-Geely-E01)（星瑞 E01 同平台）的 WiFi 热点和 root 方案。

## 进度

- ✅ 编译通过，APK 可安装到 E01
- ✅ VPN 授权正常（修复了 Android 5.1 的 API 兼容崩溃）
- 🔧 无线 HiCar 代码已完成，待实车验证
- ⏳ 有线 HiCar 待确认车机 USB 数据口

## 主要适配

- minSdk 降到 22（Android 5.1），移除 Compose UI 改传统 Views
- API 22 兼容补丁（Display.getMode / AudioTrack.Builder / setOutputSurface）
- WiFi 热点：反射 setWifiApEnabled + ExtraUtilsService root 兜底
- 蓝牙地址：7 路全自动探测，车友不需要手填
- 方向盘按键：上一首 / 下一首 / 播放暂停

## 声明

HiCar 是华为技术有限公司的商标。本项目与华为、吉利、亿咖通等任何公司无关，未获得它们的授权或认可。按现状提供，使用风险自负。
