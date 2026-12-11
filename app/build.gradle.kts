import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}

// 发布签名：密钥不进仓库。环境变量 OPENHC_SIGNING 或 local.properties 里的 openhc.signing 指向一份配置文件
// （storeFile、storePassword、keyAlias、keyPassword）；都没有时正式包不签名，调试包照常用调试密钥。
val signingProperties: Properties? = (
    providers.environmentVariable("OPENHC_SIGNING").orNull
        ?: localProperties.getProperty("openhc.signing")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { path -> Properties().apply { file(path).inputStream().use { load(it) } } }

// 连接参数（openhc-identity.json，格式见 docs/identity.example.json）：不进仓库，构建时从本机目录打进 assets。
// 环境变量 OPENHC_IDENTITY_DIR 优先，其次 local.properties 的 openhc.identity.dir；都没有就不打包，装上后首页提示缺少。
val identityFileName = "openhc-identity.json"
val identityDir: File? = (
    providers.environmentVariable("OPENHC_IDENTITY_DIR").orNull
        ?: localProperties.getProperty("openhc.identity.dir")
    )
    ?.takeIf { it.isNotBlank() }
    ?.let { file(it) }
    ?.also { dir ->
        val names = dir.listFiles()?.map { it.name }?.sorted()
        require(names == listOf(identityFileName)) {
            "连接参数目录 $dir 里必须只有 $identityFileName（实际：$names），防止把别的私有文件打进安装包"
        }
    }

android {
    namespace = "io.github.gcbond.openhc"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        // 2026-12-09 车主：包名不再沿用上游的 io.github.gcbond.openhc（和上游、其它分支装在同一台车机上会互相顶掉）。
        // 只改 applicationId；代码里的包名（namespace）不动。改包名后，旧版本不能覆盖升级：要先退出旧版再卸载，重新配对。
        applicationId = "com.brunomarz.e01link"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        // E01 适配版构建标识：诊断页显示，避免测错版本
        buildConfigField("String", "BUILD_ID", "\"e01-${System.currentTimeMillis() / 1000}\"")
        // versionCode = 主版本 × 10000 + 次版本 × 100 + 补丁号。
        // 0.2.69：补丁版蓝牙组件 gocsdk-hicar 加了判空（登记监听的函数在主上下文不存在时直接返回），文件指纹随之变化。
        versionCode = 290
        versionName = "0.2.90-e01"
    }

    sourceSets {
        getByName("main") {
            identityDir?.let { assets.srcDir(it) }
        }
    }

    signingConfigs {
        signingProperties?.let { props ->
            create("release") {
                storeFile = file(props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // E01 适配：开启 R8 代码压缩（isDebuggable=false 是必须的——debuggable 时 R8 被禁用）。
            // DEX 12→2，安装 5分钟→1-2分钟，内存占用降低。
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // 2026-12-09：E01Link 发出去的都是这种包，有发布密钥时一律用它签名（放在 local.properties 的 openhc.signing 指向的配置里），
            // 这样每出一版都能覆盖安装；密钥不进仓库。
            signingProperties?.let { signingConfig = signingConfigs.getByName("release") }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources {
            // BouncyCastle（core:auth 用）和 jspecify 都带了这份 OSGi 清单，打包时重名；安卓用不到 OSGi 清单。
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            // 2026-12-10：BouncyCastle 的后量子签名 Picnic 带的三张大表（压缩后 1.15 MB）。认证库用的是椭圆曲线和 AES，
            // 用不到 Picnic；表不进包，相关的类没人调用就不会去读它们。
            excludes += "org/bouncycastle/pqc/crypto/picnic/*"
        }
    }
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:session"))
implementation(project(":core:instrument"))
    implementation(project(":platform"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.zxing.core)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.appcompat)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
    // 2026-12-10 晚：在电脑上跑安卓的界面代码（Robolectric 用的就是安卓 5.1 的真实系统库），换配色、弹窗这些不用上车也能验。
    testImplementation("org.robolectric:robolectric:4.15.1")
}
