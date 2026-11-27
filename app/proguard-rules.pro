# OpenHC E01 ProGuard 规则

# 保留 Kotlin 协程
-keep class kotlinx.coroutines.** { *; }

# 保留 kotlinx.serialization（HiCar 协议序列化用）
-keepclassmembers class kotlinx.serialization.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class io.github.gcbond.openhc.**$$serializer { *; }
-keepclassmembers class io.github.gcbond.openhc.** {
    *** Companion;
}
-keepclasseswithmembers class io.github.gcbond.openhc.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# 保留 BouncyCastle（HiCar 认证加密用）
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# 保留 ZXing（二维码生成用）
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# 保留 AndroidX（兼容库内部用反射）
-keep class androidx.core.** { *; }
-keep class androidx.appcompat.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }

# 保留反射调用的目标（Android 框架类，R8 不处理，但保险）
-keep class android.bluetooth.** { *; }
-keep class android.net.wifi.** { *; }
-keep class android.os.SystemProperties { *; }
-keep class android.os.ServiceManager { *; }

# 保留 BuildConfig
-keep class io.github.gcbond.openhc.BuildConfig { *; }

# 不警告缺失的引用（Android 5.1 上有些高版本 API 不存在）
-dontwarn android.media.**
-dontwarn android.bluetooth.**
-dontwarn android.net.wifi.**
-dontwarn javax.obex.**

# 保留 native 方法
-keepclasseswithmembernames class * {
    native <methods>;
}

# 保留 enum（协议层用 enum 做状态机）
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
