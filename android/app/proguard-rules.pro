# FerrousTV R8 / ProGuard rules (surgical JNI keep rules only)

-keep class androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }

# Keep the Rust JNI bridge class, its external methods, and callback entry point
-keep class dev.ferroustv.app.bridge.NativeEngine {
    public static ** INSTANCE;
    native <methods>;
    public void onNativeEvents(byte[]);
}

# Strip verbose and debug Android logs in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}
