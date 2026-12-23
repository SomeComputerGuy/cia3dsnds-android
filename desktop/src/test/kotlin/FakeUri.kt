package android.net

class FakeUri : Uri("fake", null, emptyList(), null) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}
