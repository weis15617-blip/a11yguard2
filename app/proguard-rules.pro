# ══════════════════════════════════════════════════════════════════
# ONNX Runtime —— 不能被 R8 混淆
# ══════════════════════════════════════════════════════════════════
#
# 崩溃原因（实测）：
#   NoSuchMethodError: no non-static method
#   "Lai/onnxruntime/NodeInfo;.<init>(Ljava/lang/String;Lai/onnxruntime/ValueInfo;)V"
#     at com.merin.a11yguard2.MainActivity.onCreate
#
# onnxruntime 的 native 层（libonnxruntime.so）通过 JNI 反射调用
# Java 层的 NodeInfo / ValueInfo 等类。R8 混淆类名后，
# native 找不到对应方法 → SIGABRT。
#
# 所以整个 ai.onnxruntime 包必须保留原名。

-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** { *; }
-keep interface ai.onnxruntime.** { *; }

# JNI 相关方法必须保留
-keepclasseswithmembernames class * {
    native <methods>;
}

# ══════════════════════════════════════════════════════════════════
# 唤醒词引擎（Java，通过反射/Jackson 加载）
# ══════════════════════════════════════════════════════════════════
# (wakeword 包已删除)
