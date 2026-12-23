package android.util

object Log {
    fun i(tag: String, message: String): Int = print("I", tag, message, null)
    fun w(tag: String, message: String): Int = print("W", tag, message, null)
    fun w(tag: String, message: String, error: Throwable?): Int = print("W", tag, message, error)
    fun e(tag: String, message: String): Int = print("E", tag, message, null)
    fun e(tag: String, message: String, error: Throwable?): Int = print("E", tag, message, error)
    fun d(tag: String, message: String): Int = 0

    private fun print(level: String, tag: String, message: String, error: Throwable?): Int {
        System.err.println("$level/$tag: $message")
        error?.printStackTrace()
        return 0
    }
}

object Base64 {
    const val NO_WRAP = 2

    fun encodeToString(bytes: ByteArray, flags: Int): String =
        java.util.Base64.getEncoder().encodeToString(bytes)
}
