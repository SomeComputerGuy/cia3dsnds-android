package android.net

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

open class Uri internal constructor(
    open val scheme: String?,
    open val authority: String?,
    internal val segments: List<String>,
    private val filePath: String?,
) {
    open val path: String?
        get() = filePath ?: segments.joinToString("/", prefix = "/")

    open val lastPathSegment: String?
        get() = filePath?.let { File(it).name }
            ?: segments.lastOrNull()?.let { File(it).name }

    override fun toString(): String =
        "$scheme://${authority.orEmpty()}" + if (filePath != null) {
            "/" + encode(filePath)
        } else {
            segments.joinToString("") { "/" + encode(it) }
        }

    override fun equals(other: Any?): Boolean =
        this === other || other is Uri && toString() == other.toString()

    override fun hashCode(): Int = toString().hashCode()

    companion object {
        @JvmField
        val EMPTY = Uri("", null, emptyList(), null)

        fun fromFile(file: File): Uri = Uri("file", null, emptyList(), file.absolutePath)

        fun parse(text: String): Uri {
            val scheme = text.substringBefore("://")
            val rest = text.substringAfter("://")
            if (scheme == "file") {
                return Uri("file", null, emptyList(), decode(rest.removePrefix("/")))
            }
            val parts = rest.split('/')
            return Uri(scheme, parts.first(), parts.drop(1).map(::decode), null)
        }

        fun encode(text: String): String =
            URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

        fun decode(text: String): String =
            URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8)
    }
}

class Network

class ConnectivityManager {
    val activeNetwork: Network? = Network()
    fun getNetworkCapabilities(network: Network): NetworkCapabilities? = NetworkCapabilities()
}

class NetworkCapabilities {
    fun hasCapability(capability: Int): Boolean = capability == NET_CAPABILITY_INTERNET

    companion object {
        const val NET_CAPABILITY_INTERNET = 12
    }
}
