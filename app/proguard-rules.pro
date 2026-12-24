# SQLCipher: native code calls back into these classes via JNI.
-keep class net.zetetic.database.** { *; }
-keepclassmembers class * { native <methods>; }
# Notification listener / receivers are referenced from the manifest (kept by AAPT rules), keep names for logs.
-keepattributes SourceFile,LineNumberTable
-dontwarn org.slf4j.**
