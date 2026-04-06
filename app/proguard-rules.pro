# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.

# Keep Gson-serialized model classes
-keep class com.muevetechilete.chessvision.lichess.** { *; }

# Keep OpenCV
-keep class org.opencv.** { *; }

# Keep UVCCamera classes
-keep class com.jiangdg.ausbc.** { *; }

# Keep OkHttp
-dontwarn okhttp3.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
