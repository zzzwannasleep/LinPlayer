# Keep readable stack traces
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Native JNI bridge — R8 cannot see calls from C/Go into Native
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class xyz.linplayer.app.core.Native { *; }

# kotlinx.serialization generated serializers & Commands.g.kt models
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class xyz.linplayer.app.**$$serializer { *; }
-keepclassmembers class xyz.linplayer.app.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class xyz.linplayer.tvlegacy.**$$serializer { *; }
-keepclassmembers class xyz.linplayer.tvlegacy.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

# Glide
-keep public class * implements com.bumptech.glide.module.GlideModule
-keep class * extends com.bumptech.glide.module.AppGlideModule {
    <init>(...);
}
-keep public enum com.bumptech.glide.load.ImageHeaderParser$** {
    **[] $VALUES;
    public *;
}

# Media3 & Jellyfin FFmpeg decoder
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class org.jellyfin.media3.** { *; }
-keep class androidx.media3.exoplayer.** { *; }

# OkHttp
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
