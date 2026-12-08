-keep class io.github.artcraftandroid.capcraft.core.** { *; }
-keep class com.google.android.filament.** { *; }
-keep class com.caverock.androidsvg.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
