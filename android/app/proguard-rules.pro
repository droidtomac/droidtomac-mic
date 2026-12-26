# Keep JNI bridge methods called from native code / reflection
-keep class com.droidmic.android.nativebridge.DroidMicNative {
    native <methods>;
}
