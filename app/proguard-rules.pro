# smbj's message bus finds its handlers by reflection.
-keep class net.engio.mbassy.** { *; }
-keepclassmembers class com.hierynomus.** { @net.engio.mbassy.listener.Handler *; }
-keepattributes *Annotation*
-dontwarn javax.el.**
-dontwarn org.slf4j.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.**
-dontwarn javax.naming.**
