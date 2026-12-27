# Keep JNI bridge class, Kotlin singleton instance, and all native methods
# whose exact names are exported by libdroidtomac_android_ffi.so (Rust cdylib).
-keep class com.droidtomac.mic.nativebridge.DroidToMacNative {
    public static final com.droidtomac.mic.nativebridge.DroidToMacNative INSTANCE;
    native <methods>;
    <methods>;
}

# General JNI safety: never rename or strip native methods or their descriptors
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep custom View constructors inflated from XML layouts
-keep class com.droidtomac.mic.ui.LevelMeterView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
