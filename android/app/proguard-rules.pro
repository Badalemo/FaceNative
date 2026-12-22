# Keep JNI callback interface and methods un-obfuscated
-keep class com.facenative.android.core.NativeBridge { *; }
-keep interface com.facenative.android.core.NativeCallback { *; }
-keep class * implements com.facenative.android.core.NativeCallback { *; }
