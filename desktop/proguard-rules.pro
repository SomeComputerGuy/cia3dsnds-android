-dontobfuscate
-dontwarn **
-dontnote **

-keep class io.github.cia3ds.jni.** { *; }
-keep class io.github.cia3ds.desktop.NativeFs { *; }
-keep class io.github.cia3ds.desktop.MainKt { public static void main(java.lang.String[]); }
-keep class io.github.cia3ds.service.DecryptionService { <init>(); }
-keep class io.github.cia3ds.util.WiiuZipFolderAccess { *; }
-keep class * extends androidx.lifecycle.AndroidViewModel { <init>(android.app.Application); }
-keepclassmembers enum * { *; }
-keepclasseswithmembers class * { native <methods>; }

-keep class android.os.PowerManager { <init>(); }
-keep class android.content.ClipboardManager { <init>(); }

-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.freedesktop.** { *; }
-keep class io.github.vinceglb.filekit.dialogs.platform.** { *; }
-keep class * implements org.freedesktop.dbus.** { *; }
-keep class org.slf4j.** { *; }
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.** { *; }
-keep class kotlinx.coroutines.swing.** { *; }
