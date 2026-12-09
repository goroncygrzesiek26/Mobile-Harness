# JohnasCode R8 / ProGuard rules (Stage 5)

# Keep readable stack traces for CrashGuard reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep all JNI native methods and classes that declare them
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.jarves.mh.runtime.NativeSpawnProcess { *; }

# zstd-jni (native library + JNI callbacks)
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# Apache Commons Compress (tar/gzip/zstd streaming)
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.dec.**

# SnakeYAML (reflection-based YAML parsing for skills/configs)
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn org.yaml.snakeyaml.**

# org.json
-keep class org.json.** { *; }

# App enums & model classes referenced via valueOf / serialization / Compose state
-keep class com.jarves.mh.model.** { *; }
-keepclassmembers enum com.jarves.mh.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# CrashGuard & LogRedactor
-keep class com.jarves.mh.CrashGuard { *; }
-keep class com.jarves.mh.LogRedactor { *; }

# Kotlin Coroutines
-dontwarn kotlinx.coroutines.**
