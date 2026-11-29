# a11yguard2 混淆规则
#
# 原则：能删就删，但保住反射和序列化用到的名字。

# ── 保留行号（崩溃栈能看）──
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ── 保留所有组件类（Manifest 里声明的）──
# 这些类被系统按名字实例化，混淆后就找不到了。
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.app.Application

# ── 无障碍服务：系统用类名反射创建 ──
-keep class com.merin.a11yguard2.GuardA11yService { *; }
-keep class com.merin.a11yguard2.TapAgentService { *; }
-keep class com.merin.a11yguard2.AssistantBridge { *; }

# ── Shizuku（AIDL + 反射）──
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# ── View / 序列化 ──
-keepclasseswithmembers class * {
    public <init>(android.content.Context, android.util.AttributeSet);
}
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    !static !transient <fields>;
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ── 关掉警告噪音 ──
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlin.**
-dontwarn androidx.**
