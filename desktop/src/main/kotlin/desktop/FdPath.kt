package io.github.cia3ds.util

import android.os.ParcelFileDescriptor
import io.github.cia3ds.desktop.NativeFs

internal fun fdPath(pfd: ParcelFileDescriptor): String = NativeFs.path(pfd.fd).orEmpty()
