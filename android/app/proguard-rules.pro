# Keep JNI bridge methods called from native code / reflection
-keep class com.droidtomac.mic.nativebridge.DroidToMacNative {
    native <methods>;
}
