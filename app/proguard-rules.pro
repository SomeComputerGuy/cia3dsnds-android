# Native methods called from JNI
-keepclasseswithmembernames class * {
    native <methods>;
}

-keep class io.github.cia3ds.jni.NativeProgressCallback { *; }
-keep class io.github.cia3ds.jni.NativeLogCallback { *; }
-keep class io.github.cia3ds.jni.NativeSniffCancelCallback { *; }
-keep class io.github.cia3ds.jni.Cia3ds { *; }
-keep class io.github.cia3ds.jni.DecryptResult { *; }

# PreviewResult is constructed and its fields set from native code (JNI FindClass
# + GetFieldID), so its name, no-arg ctor, and fields must survive shrinking.
-keep class io.github.cia3ds.jni.Cia3ds$PreviewResult { *; }
-keep class io.github.cia3ds.jni.Cia3ds$NdsInfoResult { *; }
-keep class io.github.cia3ds.jni.ArchiveScanResult { *; }
-keep class io.github.cia3ds.jni.ArchiveExtractResult { *; }
-keep class io.github.cia3ds.jni.ArchiveCallback { *; }
-keep class io.github.cia3ds.jni.ArchiveNative { *; }
-keep class io.github.cia3ds.jni.Cia3ds$CiaProfileResult { *; }
-keep class io.github.cia3ds.jni.Cia3ds$BundleListResult { *; }
-keep class io.github.cia3ds.jni.Cia3ds$WiiuProbeResult { *; }
-keep class io.github.cia3ds.jni.WuaTitleInfo { *; }
-keep class io.github.cia3ds.jni.WiiuFolderTitle { *; }
-keep class io.github.cia3ds.jni.WiiuFolderAccess { *; }
-keep class io.github.cia3ds.jni.WiiuTreeFolderAccess { *; }
-keep class io.github.cia3ds.jni.WiiuBundleSource { *; }
-keep class io.github.cia3ds.jni.WiiuFileFolderAccess { *; }
-keep class io.github.cia3ds.util.WiiuZipFolderAccess { *; }
-keepclassmembers enum io.github.cia3ds.ui.ThemePref { *; }
