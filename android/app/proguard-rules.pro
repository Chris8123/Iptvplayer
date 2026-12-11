# JNA / UniFFI: Klassen werden per Reflexion angesprochen
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class de.iptvplayer.core.** { *; }
-dontwarn java.awt.**
# JNA ruft Callback-/Structure-Mitglieder per Reflexion auf (UniFFI-Bindings)
-keepclassmembers class * extends com.sun.jna.Structure { public *; }
-keepclassmembers class * implements com.sun.jna.Callback { public *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
