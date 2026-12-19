package `is`.xyz.mpv.net

import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class RemoteAddressTest {
    @Test fun splitExistingSmbAndRoundTripNewFields() {
        assertEquals(RemoteAddress.Smb("nas", 445, "Movies/我的 电影"),
            RemoteAddress.splitSmb("smb://nas:445/Movies/我的%20电影"))
        assertEquals("smb://nas/Movies", RemoteAddress.smb(" nas ", "", "/Movies/").url())
        val custom = RemoteAddress.smb("192.168.1.5", "1445", "Movies\\中文 % #")
        assertEquals("Movies/中文 % #", custom.path)
        assertEquals(1445, custom.port)
        assertEquals(custom, RemoteAddress.splitSmb(custom.url()))
        val ipv6 = RemoteAddress.smb("[fd00::1]", "445", "Video")
        assertEquals(ipv6, RemoteAddress.splitSmb(ipv6.url()))
    }

    @Test fun rejectMalformedSmbFields() {
        for (port in listOf("-1", "0", "65536", "abc")) {
            assertThrows(IllegalArgumentException::class.java) { RemoteAddress.smb("nas", port, "movies") }
        }
        for (path in listOf("", "/", "..", "films/../secret")) {
            assertThrows(IllegalArgumentException::class.java) { RemoteAddress.smb("nas", "445", path) }
        }
        for (host in listOf("nas:555", "smb://nas", "name@nas", "nas/path", "")) {
            assertThrows(Exception::class.java) { RemoteAddress.smb(host, "445", "movies") }
        }
    }

    @Test fun davAutoCompletesMissingSchemeAndKeepsCustomPort() {
        assertEquals(RemoteAddress.Dav("https://nas/", "http://nas/"), RemoteAddress.dav(" nas "))
        val dav = RemoteAddress.dav("nas.local:5005/media files")
        assertEquals("https://nas.local:5005/media%20files", dav.url)
        assertEquals("http://nas.local:5005/media%20files", dav.fallback)
        assertEquals(RemoteAddress.Dav("http://[fd00::1]/dav"), RemoteAddress.dav("[fd00::1]:80/dav"))
        assertEquals(RemoteAddress.Dav("http://nas:8080/dav/"), RemoteAddress.dav("http://nas:8080/dav/"))
        assertNull(RemoteAddress.dav("nas:443/dav").fallback)
        assertNull(RemoteAddress.dav("https://nas:8443/dav").fallback)
    }

    @Test fun noDowngradeAfterTlsValidationOrAuthenticationFailure() {
        assertTrue(RemoteAddress.canTryHttp(ConnectException()))
        assertTrue(RemoteAddress.canTryHttp(SSLException("Unrecognized SSL message, plaintext connection?")))
        assertTrue(RemoteAddress.canTryHttp(SSLHandshakeException("SSL routines:WRONG_VERSION_NUMBER")))
        assertFalse(RemoteAddress.canTryHttp(SSLHandshakeException("certificate")))
        assertFalse(RemoteAddress.canTryHttp(java.net.SocketTimeoutException("Read timed out")))
        assertFalse(RemoteAddress.canTryHttp(SSLPeerUnverifiedException("hostname")))
        assertFalse(RemoteAddress.canTryHttp(java.io.IOException("HTTP 401")))
    }

    @Test fun rejectAmbiguousDavInputs() {
        for (text in listOf("https://", "name:passwd@host", "ftp://nas", "nas/dav?secret=1", "nas:99999", "nas/dav#foo")) {
            assertThrows(IllegalArgumentException::class.java) { RemoteAddress.dav(text) }
        }
    }
}
