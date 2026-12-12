# Native methods called from JNI
-keepclasseswithmembernames class * {
    native <methods>;
}

# Progress / log / sniff-cancel callbacks invoked from native code
-keep class io.github.cia3ds.jni.NativeProgressCallback { *; }
-keep class io.github.cia3ds.jni.NativeLogCallback { *; }
-keep class io.github.cia3ds.jni.NativeSniffCancelCallback { *; }
-keep class io.github.cia3ds.jni.Cia3ds { *; }
-keep class io.github.cia3ds.jni.DecryptResult { *; }

# PreviewResult is constructed and its fields set from native code (JNI FindClass
# + GetFieldID), so its name, no-arg ctor, and fields must survive shrinking.
-keep class io.github.cia3ds.jni.Cia3ds$PreviewResult { *; }

# NdsInfoResult is likewise constructed and filled from native code
# (nativeNdsInfo: FindClass + no-arg ctor + GetFieldID text/icon/failed).
-keep class io.github.cia3ds.jni.Cia3ds$NdsInfoResult { *; }

# WiiuProbeResult is likewise constructed and filled from native code
# (nativeWiiuProbe: FindClass + no-arg ctor + GetFieldID text/icon/failed).
-keep class io.github.cia3ds.jni.Cia3ds$WiiuProbeResult { *; }

# WuaTitleInfo is parsed in Kotlin from the .wua lister's text lines
# (nativeWiiuListWua), appTitleId/appVersion included; kept whole so
# the lister fields survive shrinking.
-keep class io.github.cia3ds.jni.WuaTitleInfo { *; }

# WiiuFolderTitle fields are read from native code (nativeWiiuProbeFolder /
# nativeWiiuFoldersToWua: GetFieldID access/isNus/tmd/ticket/titleId/version/
# dirs), and its WiiuFolderAccess methods are looked up by name on the
# access object's own class and called back from native (GetMethodID
# openContent/openFile/fileCount/filePath/fileSize), so both classes
# survive shrinking whole.
-keep class io.github.cia3ds.jni.WiiuFolderTitle { *; }
-keep class io.github.cia3ds.jni.WiiuFolderAccess { *; }
-keep class io.github.cia3ds.jni.WiiuTreeFolderAccess { *; }
# WiiuBundleSource fields are read from native code (nativeWiiuBundleToWua:
# GetFieldID kind/fd/folder), and WiiuFileFolderAccess methods are looked
# up by name on the access object's own class like the tree access, so
# both classes survive shrinking whole.
-keep class io.github.cia3ds.jni.WiiuBundleSource { *; }
-keep class io.github.cia3ds.jni.WiiuFileFolderAccess { *; }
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
