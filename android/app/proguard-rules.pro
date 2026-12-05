-keep class com.enigma.cinema.** { *; }
-keep class org.libtorrent4j.** { *; }
-keep class com.dokar.quickjs.** { *; }
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-dontwarn org.libtorrent4j.**
-dontwarn okhttp3.**
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
