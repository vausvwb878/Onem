# Keep JNI bridge classes and callback methods invoked from Rust
-keep class com.onetunnel.app.nativebridge.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep Service and TileService classes
-keep class com.onetunnel.app.vpn.ServiceVpn { *; }
-keep class com.onetunnel.app.vpn.OneTunnelTileService { *; }

# Keep Parcelize / DataStore / Coroutines essentials
-dontwarn kotlinx.coroutines.**
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
