# SQLCipher: native code calls back into these classes via JNI.
-keep class net.zetetic.database.** { *; }
-keepclassmembers class * { native <methods>; }
# Notification listener / receivers are referenced from the manifest (kept by AAPT rules), keep names for logs.
-keepattributes SourceFile,LineNumberTable
-dontwarn org.slf4j.**
# PdfBox-Android (PDF statements). Its AAR keeps the reflectively created SecurityHandlers;
# the JPEG2000 decoder is an optional separate artifact we don't ship.
-dontwarn com.gemalto.jp2.**

# Source is public; skip name obfuscation (keeps the bundle small enough to upload, readable crash traces).
-dontobfuscate
