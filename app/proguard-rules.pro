# @JavascriptInterface 方法不会被混淆器识别，必须保留
-keepclassmembers class app.floatphone.native.bridge.WebAppBridge {
    public *;
}
-keepattributes JavascriptInterface
-keepattributes *Annotation*

# OkHttp / Room 的可选依赖告警
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
