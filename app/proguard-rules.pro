# ---- 环上LLM 混淆规则（LSPosed 模块）----

# Modern Xposed API 官方推荐的保留规则：
# 1. 模块入口类必须保留，且不能被混淆（框架通过 java_init.list 反射实例化）
# 2. java_init.list 在混淆后需要重写为混淆后的类名
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}

# Compose 和 Miuix 使用库自带的 consumer rules。
# 保留 kotlinx.serialization 生成的序列化器
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}

-keep class llm.miband.littlewhite.hook.Bridge { *; }
-keep class llm.miband.littlewhite.hook.FastXiaoaiEngine { *; }

# 生产包不记录调试内容，移除调用以及只用于构造日志的表达式。
-assumenosideeffects class llm.miband.littlewhite.log.LogCollector {
    public void i(...);
    public void w(...);
    public void e(...);
    public void init(...);
}
