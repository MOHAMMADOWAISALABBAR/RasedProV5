# Keep JavaScript bridge interface exposed to WebView
-keepattributes JavascriptInterface
-keepclassmembers class com.rasedpro.astro.NativeCamera2Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
