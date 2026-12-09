# ☠ 只被 JNI 调用的东西 R8 看不到调用点,会当死代码裁掉。
#   表现是 release 崩 NoSuchMethodError -> SIGABRT,而 debug 一切正常。
#   本仓栽过一次(旧 Rust 栈的 MPVLib)。

# native 方法声明本身(Native.kt 里那些 external fun)
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# ★ 上面那条**不够**:它只保住「有 native 方法的类里的 native 方法」。
#   被 C 侧 **回调**回来的普通方法不在其中 —— 那才是当年被裁掉的那一类。
#   本层现在没有 C→Kotlin 的回调(事件走 nextEvent 轮询,不走回调),
#   但 Native 整个类必须保住:JNI 按 `Java_xyz_linplayer_app_core_Native_*`
#   这个名字找函数,类名一混淆就对不上了。
-keep class xyz.linplayer.app.core.Native { *; }

# kotlinx.serialization 的生成序列化器
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class xyz.linplayer.app.**$$serializer { *; }
-keepclassmembers class xyz.linplayer.app.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

# 崩溃上报要读得懂堆栈:行号与不混淆配置放在各 app 模块的 proguard-rules.pro 中（global option 不允许放进 consumerProguardFiles）。

# TVBox jar 在运行时用 DexClassLoader 加载,它继承 / 调用的宿主类只在反射里出现,R8 看不见。
# catvod 基类的类名和签名是外部 jar 的硬契约;jar 常直接用宿主的 OkHttp,也得原样保住。
-keep class com.github.catvod.** { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }

# WebView 的 @JavascriptInterface 方法只有 JS 调,R8 同样看不到调用点(上面第一条的同一个坑)。
# 裁掉的表现是网页里 LinPlayer.post 是 undefined —— release 静默失灵,debug 正常。
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# R8 fullMode 下会裁掉 RoomDatabase_Impl 与 WorkManager Worker 的反射构造器，导致 Release 启动即崩。
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * extends androidx.work.ListenableWorker { public <init>(android.content.Context, androidx.work.WorkerParameters); }
