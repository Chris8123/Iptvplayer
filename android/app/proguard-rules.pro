-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class de.iptvplayer.core.** { *; }
-dontwarn java.awt.**

-keepclassmembers class * extends com.sun.jna.Structure { public *; }
-keepclassmembers class * implements com.sun.jna.Callback { public *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
