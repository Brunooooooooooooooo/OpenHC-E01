<p align="center"><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="128" alt="E01Link"></p>

# E01Link

吉利 ICON 2020（Geely ICON）E01 车机 HiCar 接收端。亿咖通 ECARX、GKUI 19、FS11、MT6735、Android 5.1 / API 22。

基于开源项目 [OpenHC](https://github.com/GGBondLab/OpenHC)（GPL-3.0）改造。车机的部分核心适配不在开源范围内。

## 进度

- ✅ 有线 HiCar：投屏、声音、电话、语音助手，重插免码回连（实车验证）
- 🔧 无线 HiCar：开发中
- 🔧 仪表飞屏：已移植（默认关），待实车验证

## 实车截图

有线 HiCar，吉利 ICON 2020 E01 车机。

| | |
|---|---|
| ![桌面](screenshots/04-home-screen.png) | ![应用列表](screenshots/05-app-list.png) |
| ![日历](screenshots/01-calendar.png) | ![音乐首页](screenshots/02-music-home.png) |
| ![设置](screenshots/03-settings.png) | |

## 风险声明

本项目会借助车机的 root 通道改动车机软件：开关热点、USB 口供电开关、蓝牙相关组件等，可能造成蓝牙短暂中断、车机设置被改动，极端情况下可能需要重启车机才能恢复。是否使用请自行斟酌。建议只在了解上述影响、并接受可能后果的情况下安装；由此造成的任何损失本项目不承担责任。

## 声明

HiCar 是华为技术有限公司的商标。本项目与华为、吉利、亿咖通等任何公司无关，未获得它们的授权或认可。按现状提供，使用风险自负。
