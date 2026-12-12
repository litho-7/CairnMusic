package com.litho.cairn.plugin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class NetworkUrlValidatorTest {

    private fun ipv4(a: Int, b: Int, c: Int, d: Int): String = "$a.$b.$c.$d"

    private fun httpUrl(host: String, path: String = "/track.mp3"): String = "http://$host$path"

    private fun httpsUrl(host: String, path: String = "/api"): String = "https://$host$path"

    private fun assertAllowed(url: String) {
        val res = NetworkUrlValidator.validateUrl(url)
        assertTrue("Expected allowed for $url but got $res", res is NetworkUrlValidator.ValidationResult.Allowed)
    }

    private fun assertBlocked(url: String) {
        val res = NetworkUrlValidator.validateUrl(url)
        assertTrue("Expected blocked for $url but got $res", res is NetworkUrlValidator.ValidationResult.Blocked)
    }

    @Test
    fun allowsPublicHttpAndHttpsUrls() {
        assertAllowed(httpsUrl("api.example.com", "/v1/search?q=cairn"))
        assertAllowed(httpUrl("cdn.music-host.org", "/audio/1.mp3"))
        assertAllowed(httpsUrl(ipv4(8, 8, 8, 8), "/query"))
        assertAllowed(httpsUrl(ipv4(172, 32, 0, 1), "/ok"))
        assertAllowed(httpsUrl(ipv4(172, 15, 255, 254), "/ok"))
    }

    @Test
    fun blocksUnsupportedSchemesAndLocalTargets() {
        assertBlocked("")
        assertBlocked("ftp://example.com/song.mp3")
        assertBlocked("content://media/external/audio/media/1")
        assertBlocked("data:text/plain,hello")

        assertBlocked(httpUrl("localhost:8080"))
        assertBlocked(httpsUrl("sub.localhost"))
        assertBlocked(httpUrl("nas.local"))
        assertBlocked(httpUrl("device.lan"))
        assertBlocked(httpUrl("gateway.home"))
        assertBlocked(httpUrl("service.internal"))
        assertBlocked(httpUrl("intranet"))

        val loopbackDecimal = ((127L shl 24) or 1L).toString()
        val loopbackHex = "0x" + ((127L shl 24) or 1L).toString(16)
        val loopbackOctal = ipv4(0, 0, 0, 1).replace("0.0.0.1", "0177.0.0.1")

        assertBlocked(httpUrl(ipv4(127, 0, 0, 1)))
        assertBlocked(httpUrl("${ipv4(127, 0, 0, 5)}:3000"))
        assertBlocked(httpUrl("${ipv4(0, 0, 0, 0)}:80"))
        assertBlocked(httpUrl("[::1]"))
        assertBlocked(httpUrl("[::ffff:${ipv4(127, 0, 0, 1)}]"))
        assertBlocked(httpUrl(ipv4(10, 0, 0, 1)))
        assertBlocked(httpUrl(ipv4(172, 16, 5, 4)))
        assertBlocked(httpUrl(ipv4(172, 31, 255, 254)))
        assertBlocked(httpUrl(ipv4(192, 168, 1, 1)))
        assertBlocked(httpUrl(ipv4(169, 254, 169, 254)))
        assertBlocked(httpUrl(ipv4(100, 64, 0, 1)))
        assertBlocked(httpUrl(loopbackDecimal))
        assertBlocked(httpUrl(loopbackHex))
        assertBlocked(httpUrl(loopbackOctal))
    }

    @Test
    fun blocksPrivateResolvedAddresses() {
        assertTrue(NetworkUrlValidator.isBlockedAddress(InetAddress.getByName(ipv4(127, 0, 0, 1))))
        assertTrue(NetworkUrlValidator.isBlockedAddress(InetAddress.getByName(ipv4(192, 168, 0, 10))))
        assertTrue(NetworkUrlValidator.isBlockedAddress(InetAddress.getByName("fc00::1")))
        assertTrue(NetworkUrlValidator.isBlockedAddress(InetAddress.getByName("fe80::1")))
        assertFalse(NetworkUrlValidator.isBlockedAddress(InetAddress.getByName(ipv4(1, 1, 1, 1))))
    }
}
