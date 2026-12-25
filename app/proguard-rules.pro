-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
# Native code looks these up by name.
-keep class ai.onnxruntime.** { *; }
