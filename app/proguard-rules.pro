# JNA / Vosk (native bindings use reflection)
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.vosk.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
# Keep our services/receivers names stable (manifest refs are kept automatically)
-keepattributes *Annotation*, Signature, InnerClasses
