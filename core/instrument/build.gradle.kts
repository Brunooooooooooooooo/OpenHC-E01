// 仪表飞屏（把投屏画面推到车机的仪表）：手势 → 状态机 → 车机指令序列的纯逻辑，不依赖安卓。
// 通用配置（Java 11 字节码、JUnit、安卓 API 23 签名检查）见根目录 build.gradle.kts。
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.animalsniffer)
}

dependencies {
}
