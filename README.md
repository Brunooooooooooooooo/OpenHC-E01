# E01Link（OpenHC-E01）

给 **吉利 E01 车机**（亿咖通 E01，MT6735，GKUI19，Android 5.1）安装华为 HiCar 投屏。

E01 出厂阉割了 CarPlay、HiCar、CarLife，没有官方手机互联功能。这个项目让 E01 车主通过安装 APK 实现华为手机 HiCar 投屏。

基于开源项目 [OpenHC](https://github.com/GGBondLab/OpenHC)（GPL-3.0）改造，借鉴了 [DiPlay-Geely-E01](https://github.com/MarioZero99/DiPlay-Geely-E01)（星瑞 E01 同平台）的 WiFi 热点和 root 方案。

## 进度

- ✅ 有线 HiCar：投屏、声音、电话、语音助手，重插免码回连（实车验证）
- 🔧 无线 HiCar：开发中，车机拨通手机后握手尚未成功，待实车日志定位
- 🔧 仪表飞屏：已有方案，未移植（`docs/CLUSTER-FLY-PORT-PLAN.md`）

## 主要适配

- minSdk 降到 22（Android 5.1），改用传统 Views，补了一批 API 22 兼容
- WiFi 热点：反射 `setWifiApEnabled`，车机厂商 ExtraUtilsService root 兜底
- 蓝牙地址：多路自动探测，车友不需要手填
- 蓝牙：E01 的蓝牙芯片由车机自带的 `车机蓝牙组件` 进程独占管理，普通应用用不了。本应用运行时用 root 把这个进程临时换成一份带 SPP 拨号能力的版本，用来给手机拨 HiCar 的蓝牙通道；应用退出时换回原车进程。替换版的来源和打补丁的脚本见 `tools/e01/`，仓库不附带二进制
- USB 过流保护后可在应用内恢复 USB 口，不用重启车机
- 熄屏 / 关机时自动停连接、恢复车机原状

## 风险声明

本项目会借助车机的 root 通道改动车机软件：临时替换系统蓝牙进程、开关热点、改 USB 口供电开关，可能造成蓝牙短暂中断、车机设置被改动，极端情况下可能需要重启车机才能恢复。是否使用请自行斟酌。建议只在了解上述影响、并接受可能后果的情况下安装；由此造成的任何损失本项目不承担责任。

## 声明

HiCar 是华为技术有限公司的商标。本项目与华为、吉利、亿咖通等任何公司无关，未获得它们的授权或认可。按现状提供，使用风险自负。
