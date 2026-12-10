-keep class io.github.artcraftandroid.capcraft.core.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class io.github.artcraftandroid.capcraft.core.NativeRustBridge {
    native <methods>;
}
-keep class com.google.android.filament.** { *; }
-keep class com.caverock.androidsvg.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class app.rive.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class androidx.media3.transformer.** { *; }

