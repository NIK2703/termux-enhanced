# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in android-sdk/tools/proguard/proguard-android.txt
# You can edit the include path and order by changing the proguardFiles
# directive in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

-dontobfuscate
#-renamesourcefileattribute SourceFile
#-keepattributes SourceFile,LineNumberTable

# JNI callbacks resolved by name from native code (Ghostty scene/SSH).
-keepclassmembers class com.termux.terminal.GhosttyNative {
    public static void onNativeScenePublished(long, int, int, int, int);
    public static void onNativeSceneDropped(long);
}
-keepclassmembers class com.termux.terminal.GhosttySessionWorker {
    public void onNativeSshOutput(byte[]);
    public void onNativeSshClosed();
}
