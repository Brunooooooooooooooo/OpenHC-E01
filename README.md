<p align="center"><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="128" alt="E01Link"></p>

# E01Link

吉利 ICON 2020（Geely ICON）E01 车机 HiCar 接收端。

亿咖通 ECARX、GKUI 19、FS11、MT6735、Android 5.1 / API 22。

═══ 测试车机系统信息 ═══

Android: 5.1 (API 22)

型号: alps / E01

固件: SW0SX120418H5066.00010

内核: 3.10.65+

其它搭载E01的同平台车型皆可参与测试，确认固件版本一致或相近即可，可自行测试回传诊断报告。

包括但不限于嘉际、星越、星瑞、博越、博瑞等车型

基于开源项目 [OpenHC](https://github.com/GGBondLab/OpenHC)（GPL-3.0）改造。

## 进度

当前版本 0.2.40-e01（2026-12-04）。

已实车验证：

- ✅ 有线 HiCar：投屏、声音、电话、语音助手，重插免码回连
- ✅ 退出后车机恢复原状
- ✅ 界面大小 / 画面流畅度 / 按压反馈；车机日夜信号
- ✅ 诊断导出到 U 盘
- ✅ 投屏中按车机主页键再切回投屏，正常（0.2.27已修复）
- ✅ 导航播报声音和音乐已正常（0.2.38已修复）
- ✅ USB 口稳定性：车机显示「USB 过流保护」，自动重置USB接口供电和数据，恢复连接

开发中，等实车：

- 🔧 根据车型自动更改车型图标以及手机上车型型号、待实车验证
- 🔧 仪表飞屏：已移植（默认关），翻页通了、画面待验（0.2.20 → 0.2.27）
- 🔧 仪表音乐卡片：歌名、歌手进仪表（0.2.27）
- 🔧 无线 HiCar：还没通。车机主动连手机在鸿蒙 NEXT 手机上走不通，改走手机主动连车机，已有测试入口（0.2.25 → 0.2.26）

## 测试须知

[下载安装包](https://pan.quark.cn/s/7a8a4a3ab028)  使用前请务必查看测试须知。

目前稳定版本只支持有线连接，由于E01车机对于USB数据接口有电流限制（已知吉利ICON为5V 0.5A、星瑞为5V 0.94A），如果直接使用标准USB线缆直插手机，手机端只显示充电，无法发起有效的USB数据连接，会造成有线连接无效。

故想正常使用有线连接必须使用带供电的USB线缆，但由于普通供电线缆供电端V+ V-与车机端USB接口V+ V-互通，直接使用会引起车机端USB接口电流过高，从而引发硬件比较器出现峰值，系统内核会在车机屏幕弹窗“检测到USB过流，请更换USB设备”，之后限制该USB接口的数据传输功能，只保留供电。也会造成连接失效。

有三种办法解决：

1.使用供电端与数据端电源分开的特殊Y型线缆即可解决，各大电商平台有售，自行购买，与本人无利益关系；

2.使用普通带供电的USB线缆，自行动手改造，断掉数据端的V+ 和屏蔽层即可，但此方法对自身能力要求较高，酌情考虑，且有一定风险，请知悉；

3.本项目已调研过相关问题，特在程序本身设定了恢复USB接口数据的功能，使用普通带供电的USB线缆，经程序恢复，也可正常连接有线Hicar，本人测试可稳定恢复，但具体涉及车机部分软件改动，请自行斟酌

另：由于车机USB接口的以上限制，对用户使用较不友好，所以本项目终极目标为有线无感连接，有线只是无奈之举。但本人时间有限，非专业软件开发人员，故而无线进度不能保证，且无法预估后期是否一定能做到项目的最终目标，还望各位车友海涵。

以下附已经测试的各个版本APK截图

<img width="783" height="1088" alt="image" src="https://github.com/user-attachments/assets/86be935d-53c5-4b66-8c57-9d2a1ec151c6" />

## 实车截图

有线 HiCar，吉利 ICON 2020 E01 车机。


<img width="1920" height="720" alt="709591f11f4412c9eb5e68d0faf336c4" src="https://github.com/user-attachments/assets/a5b2f356-994f-461b-a875-888561de72d0" />
<img width="1920" height="720" alt="9cbe058b9f6784fd4fcb0b5523603bae" src="https://github.com/user-attachments/assets/6d20c53a-2b8d-4dc4-9b04-1a9ca0b042ab" />
<img width="1920" height="720" alt="8b260e491cf59641120b9a49c3f1271d" src="https://github.com/user-attachments/assets/d0255a00-76aa-4003-81dc-1751e69bba2c" />
<img width="1920" height="720" alt="0115538cde411adc2e5311491c583646" src="https://github.com/user-attachments/assets/1025f30d-8cb7-4801-acf2-091dd3d07a41" />
<img width="1920" height="720" alt="34bf07d58736ae46d93538eed6240b7d" src="https://github.com/user-attachments/assets/e8f408b3-b965-4585-97c0-91261606b874" />
<img width="1920" height="720" alt="a150a158ed3e1c27625ded43dee5cb31" src="https://github.com/user-attachments/assets/b7e3ac5b-56ad-4417-b1b0-856fe32f545f" />


## 风险声明

本项目会借助车机的厂商预留通道改动车机软件：开关热点、USB 口供电开关、蓝牙相关组件等，可能造成蓝牙短暂中断、车机设置被改动，极端情况下可能需要重启车机才能恢复。是否使用请自行斟酌。

# 建议只在了解上述影响、并接受可能后果的情况下安装；由此造成的任何损失本项目不承担责任。

## 声明

HiCar 是华为技术有限公司的商标。本项目与华为、吉利、亿咖通等任何公司无关，未获得它们的授权或认可。按现状提供，使用风险自负。
