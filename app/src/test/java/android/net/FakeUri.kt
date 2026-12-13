// SPDX-License-Identifier: GPL-3.0-only

package android.net

import android.os.Parcel

// A concrete Uri for JVM unit tests: the stub android.jar throws
// on every Uri factory and constructor, and Uri itself is
// abstract, so tests that only need an opaque Uri token (stored
// in a request object, never called into) allocate an instance
// of this class without running its constructor. Living in
// android.net is what lets it extend Uri at all (Uri's
// constructor is package-private). Equality is identity: the
// stub's Uri.equals throws "not mocked", and snapshot-state
// writes (which compare old and new values) meet it on any
// token a test stores in state. Test sources only.
class FakeUri : Uri() {
    override fun buildUpon(): Uri.Builder = throw UnsupportedOperationException()
    override fun getAuthority(): String? = null
    override fun getEncodedAuthority(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getEncodedPath(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getEncodedSchemeSpecificPart(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getFragment(): String? = null
    override fun getHost(): String? = null
    override fun getLastPathSegment(): String? = null
    override fun getPath(): String? = null
    override fun getPathSegments(): MutableList<String> = mutableListOf()
    override fun getPort(): Int = -1
    override fun getQuery(): String? = null
    override fun getScheme(): String? = null
    override fun getSchemeSpecificPart(): String? = null
    override fun getUserInfo(): String? = null
    override fun isHierarchical(): Boolean = false
    override fun isRelative(): Boolean = false
    override fun toString(): String = "fake:///"
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) = Unit
}
