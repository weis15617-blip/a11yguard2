# ══════════════════════════════════════════════════════════════════
# a11yguard2 R8 规则（v5.0.0）
# ══════════════════════════════════════════════════════════════════

# ── 无障碍服务：绝对不能被混淆或移除 ──
#
# 系统通过 AndroidManifest 里的类名直接实例化这些 Service。
# R8 重命名后系统找不到类 → 服务无法启动（表现为「服务无法开启」）。
-keep class com.merin.a11yguard2.GuardA11yService { *; }
-keep class com.merin.a11yguard2.TapAgentService { *; }
-keep class com.merin.a11yguard2.ShortcutActivity { *; }
-keep class com.merin.a11yguard2.BootReceiver { *; }
-keep class com.merin.a11yguard2.MainActivity { *; }

# 所有 Service / Receiver / Activity 子类保留构造器（系统反射创建）
-keepclassmembers class * extends android.app.Service {
    public <init>(...);
}
-keepclassmembers class * extends android.content.BroadcastReceiver {
    public <init>(...);
}
-keepclassmembers class * extends android.app.Activity {
    public <init>(...);
}

# ── JNI 方法必须保留（R8 会按名字找不到）──
-keepclasseswithmembernames class * {
    native <methods>;
}

# ── 反射用到的类（Gson/Jackson 风格序列化）──
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# 保留数据类（备份/恢复用 JSON 序列化，字段名必须保留）
-keep class com.merin.a11yguard2.BackupCodec$* { *; }
-keep class com.merin.a11yguard2.LegacyCodec$* { *; }

# ── Shizuku ──
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# ── 关掉 R8 对无障碍回调的激进优化 ──
# 无障碍服务的回调由系统调用，R8 看不到调用者会当成死代码删掉
-keepclassmembers class * extends android.accessibilityservice.AccessibilityService {
    public *;
}

# 不打印混淆映射警告
-dontwarn org.jetbrains.annotations.**

# ── BroadcastReceiver.onReceive 必须保留 ──
#
# 踩过的坑（v5.0.0）：只 keep 了类本身和构造器，没 keep onReceive 方法。
# R8 看不到「谁调用 onReceive」（系统通过反射调），当成死代码删掉了。
# 结果：桌面快捷方式点了完全没反应，run-as cat diag.log 里连 shortcut 行都没有。
#
# 必须显式 keep 所有 Receiver 的 onReceive 方法。
-keepclassmembers class * extends android.content.BroadcastReceiver {
    public void onReceive(android.content.Context, android.content.Intent);
}

# ── AccessibilityService 的回调同理 ──
#
# 这些方法由系统调用，R8 看不到调用者，会删掉或改名
-keepclassmembers class * extends android.accessibilityservice.AccessibilityService {
    public void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent);
    public void onInterrupt();
    public boolean onKeyEvent(android.view.KeyEvent);
    public void onServiceConnected();
    public void onUnbind(android.content.Intent);
    public boolean onGesture(int);
    public boolean onMagnificationChanged(android.graphics.Region, android.graphics.Matrix, float, float);
    protected void onServiceConnected();
}
