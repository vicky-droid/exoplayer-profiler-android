# Calls woven in by the com.exoplayerprofiler Gradle plugin (opted-in minified variants only).
-keep class com.exoplayerprofiler.ExoPlayerProfiler {
    public static void onBuilderContext(android.content.Context);
    public static void onPlayerBuilt(androidx.media3.exoplayer.ExoPlayer);
    public static void observeAds(java.lang.Object);
    public static java.lang.Object wrapAdEventListener(java.lang.Object);
    public static java.lang.Object wrapAdErrorListener(java.lang.Object);
}
-dontwarn com.google.ads.interactivemedia.v3.**
