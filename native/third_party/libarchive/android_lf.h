#ifndef CIA3DS_ANDROID_LF_H_INCLUDED
#define CIA3DS_ANDROID_LF_H_INCLUDED

/* Intentionally empty. Upstream libarchive's contrib/android
 * android_lf.h redirects off_t and the file APIs to their 64-bit
 * variants for Android builds without large-file support. This
 * project already defines _FILE_OFFSET_BITS=64 globally (see
 * native/CMakeLists.txt; the *64 interfaces exist from API 24,
 * our minSdk), so bionic provides the 64-bit forms itself and
 * the redirect macros would only fight its headers. */

#endif /* CIA3DS_ANDROID_LF_H_INCLUDED */
