package io.github.cia3ds.util

import android.os.ParcelFileDescriptor

internal fun fdPath(pfd: ParcelFileDescriptor): String = "/proc/self/fd/${pfd.fd}"
