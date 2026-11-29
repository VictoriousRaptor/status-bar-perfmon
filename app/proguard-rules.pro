# Keep Xposed module entry point declared in META-INF/xposed/java_init.list
-keep class com.burning.statusbarperfmon.xposed.XposedEntry {
    <init>();
    *;
}

# Keep libxposed API/service classes, AIDL stubs, and XposedProvider
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**
