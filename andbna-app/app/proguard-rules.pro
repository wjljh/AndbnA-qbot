# AndbnA Release R8 / ProGuard 规则

# 保留行号与源文件，便于线上崩溃堆栈排查
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault

# ── 1. Chaquopy Python 运行时（JNI / Cython 反射与回调） ──────────────────────
-keep class com.chaquo.python.** { *; }
-keep class kotlin.jvm.functions.** { *; }
-keep class kotlin.jvm.internal.FunctionBase { *; }
-keep class kotlin.reflect.KAnnotatedElement { *; }
-dontwarn org.jetbrains.annotations.NotNull

# ── 2. Shizuku & AIDL UserService（uid 2000 进程经 Class.forName 反射实例化） ──
-keep class com.wjljh.andbna.local.UserService { *; }
-keep class com.wjljh.andbna.local.IUserService { *; }
-keep class com.wjljh.andbna.local.IUserService$** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }
-keep class * implements android.os.IInterface { *; }
-keep class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# ── 3. Compose Ripple / Material / Miuix / MaterialKolor 反射与枚举 valueOf ───
-keep class androidx.compose.material.ripple.** { *; }
-keepclassmembers class androidx.compose.material.ripple.** { *; }
-keep class top.yukonga.miuix.kmp.theme.** { *; }
-keep class top.yukonga.miuix.kmp.blur.** { *; }
-keep class top.yukonga.miuix.kmp.glass.** { *; }
-keep class top.yukonga.miuix.kmp.utils.** { *; }
-keep class com.materialkolor.PaletteStyle { *; }
-keep class com.materialkolor.dynamiccolor.ColorSpec { *; }
-keep class com.materialkolor.dynamiccolor.ColorSpec$** { *; }
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# ── 4. ViewModel（viewModel() 反射构造）与组件 ────────────────────────────────
-keep class com.wjljh.andbna.ui.viewmodel.** { *; }
-keep class * extends androidx.lifecycle.ViewModel {
    public <init>(...);
}
