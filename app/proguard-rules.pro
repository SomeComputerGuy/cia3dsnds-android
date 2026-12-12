# Native methods called from JNI
-keepclasseswithmembernames class * {
    native <methods>;
}

# Progress / log / seed / sniff-cancel callbacks invoked from native code
-keep class io.github.cia3ds.jni.NativeProgressCallback { *; }
-keep class io.github.cia3ds.jni.NativeLogCallback { *; }
-keep class io.github.cia3ds.jni.NativeSeedFetcherCallback { *; }
-keep class io.github.cia3ds.jni.NativeSniffCancelCallback { *; }
-keep class io.github.cia3ds.jni.Cia3ds { *; }
-keep class io.github.cia3ds.jni.DecryptResult { *; }

# PreviewResult is constructed and its fields set from native code (JNI FindClass
# + GetFieldID), so its name, no-arg ctor, and fields must survive shrinking.
-keep class io.github.cia3ds.jni.Cia3ds$PreviewResult { *; }

# NdsInfoResult is likewise constructed and filled from native code
# (nativeNdsInfo: FindClass + no-arg ctor + GetFieldID text/icon/failed).
-keep class io.github.cia3ds.jni.Cia3ds$NdsInfoResult { *; }

# Archive results are constructed and filled from native code (JNI
# FindClass + no-arg ctor + GetFieldID), and ArchiveCallback methods
# are looked up by name, so these must survive shrinking.
-keep class io.github.cia3ds.jni.ArchiveScanResult { *; }
-keep class io.github.cia3ds.jni.ArchiveExtractResult { *; }
-keep class io.github.cia3ds.jni.ArchiveCallback { *; }
-keep class io.github.cia3ds.jni.ArchiveNative { *; }

# CiaProfileResult is constructed and filled from native code too
# (nativeCiaProfile: FindClass + no-arg ctor + GetFieldID
# kind/alreadyDecrypted/isNcsd).
-keep class io.github.cia3ds.jni.Cia3ds$CiaProfileResult { *; }

# BundleListResult is constructed and filled from native code
# (nativeListBundle: FindClass + no-arg ctor + GetFieldID), so its
# name, ctor and fields must survive.
-keep class io.github.cia3ds.jni.Cia3ds$BundleListResult { *; }

# ThemePref is persisted by enum name (SharedPreferences) and read
# back with valueOf, across releases: its constant names must
# survive shrinking, or a name stored by one release resets the
# theme to System in the next.
-keepclassmembers enum io.github.cia3ds.ui.ThemePref { *; }
