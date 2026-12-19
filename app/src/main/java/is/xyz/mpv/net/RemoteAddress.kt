package `is`.xyz.mpv.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.ConnectException
import java.net.URI
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

internal object RemoteAddress {
    data class Smb(val host: String, val port: Int, val path: String) {
        fun url(): String = URI("smb", null, host, if (port == 445) -1 else port,
            "/$path", null, null).toASCIIString()
    }

    fun splitSmb(url: String): Smb {
        val uri = URI(url.replace(" ", "%20"))
        require(uri.scheme.equals("smb", true) && uri.rawUserInfo == null &&
            uri.query == null && uri.fragment == null)
        return smb(requireNotNull(uri.host), if (uri.port == -1) "" else uri.port.toString(), uri.path)
    }

    fun smb(address: String, port: String, path: String): Smb {
        val host = address.trim().removeSurrounding("[", "]")
        require(host.isNotEmpty() && host.none { it.isWhitespace() || it in "/\\@?#[]" })
        val number = port.trim().ifEmpty { "445" }.toInt()
        require(number in 1..65535)
        val parts = path.trim().replace('\\', '/').split('/').filter(String::isNotEmpty)
        require(parts.isNotEmpty() && parts.all(NetworkSource::safeName))
        val result = Smb(host, number, parts.joinToString("/"))
        require(URI(result.url()).host != null)
        return result
    }

    data class Dav(val url: String, val fallback: String? = null)

    fun dav(address: String): Dav {
        val text = address.trim()
        require(text.isNotEmpty() && '\\' !in text && text.none(Char::isISOControl))
        val explicit = "://" in text
        val raw = if (explicit) text else "https://$text"
        val authority = raw.substringAfter("://").substringBefore('/')
        require(authority.isNotBlank() && '@' !in authority && !authority.endsWith(':'))
        val url = raw.toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        if (explicit) return Dav(url.toString())
        // Reparse the authority so an omitted port becomes 80, while a
        // custom DAV port survives a retry on a plain HTTP NAS.
        val http = "http://$text".toHttpUrl().toString()
        if (url.port == 80) return Dav(http)
        return Dav(url.toString(), if (authority.endsWith(":443")) null else http)
    }

    fun canTryHttp(error: Throwable): Boolean = when (error) {
        is SSLPeerUnverifiedException -> false
        is ConnectException -> true
        is SocketTimeoutException -> error.message.orEmpty().contains("connect", ignoreCase = true)
        is SSLException -> {
            // Conscrypt and the JVM report plain HTTP on a TLS socket differently.
            val detail = error.message.orEmpty().lowercase()
            "wrong_version_number" in detail || "wrong version number" in detail ||
                "plaintext connection" in detail || "unknown_protocol" in detail
        }
        else -> false
    }
}
