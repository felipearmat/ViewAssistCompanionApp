
# The native frontend creates ProcessOutput through JNI (constructor ([FI)V); R8 must keep it
# and the native methods, or a release build crashes with NoSuchMethodError (casa fork, 09/12).
-keep class com.example.microfeatures.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
