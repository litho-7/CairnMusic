package com.litho.cairn.plugin.lx

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class EndpointCooldownTrackerTest {

    @Test
    fun coolsDownHostOnDnsAndNetworkFailuresAndExpires() {
        var now = 1_000L
        val tracker = EndpointCooldownTracker(clockMs = { now })
        val url = "https://alpha.example.com/lx/api/?source=wy&songmid=123"

        assertNull(tracker.checkBlocked(url, "GET"))

        tracker.recordFailure(url, UnknownHostException("Unable to resolve host"))
        assertNotNull(tracker.checkBlocked("https://alpha.example.com/other/path", "POST"))

        now += EndpointCooldownTracker.DNS_COOLDOWN_MS - 1L
        assertNotNull(tracker.checkBlocked(url, "GET"))

        now += 1L
        assertNull(tracker.checkBlocked(url, "GET"))

        tracker.recordFailure(url, SSLHandshakeException("handshake failed"))
        assertNotNull(tracker.checkBlocked(url, "GET"))

        now += EndpointCooldownTracker.NETWORK_COOLDOWN_MS
        assertNull(tracker.checkBlocked(url, "GET"))

        tracker.recordFailure(url, SocketTimeoutException("connect timed out"))
        assertNotNull(tracker.checkBlocked(url, "GET"))

        now += EndpointCooldownTracker.NETWORK_COOLDOWN_MS
        assertNull(tracker.checkBlocked(url, "GET"))

        tracker.recordFailure(url, InterruptedIOException("timeout"))
        assertNotNull(tracker.checkBlocked(url, "GET"))

        // Generic IOException must not poison the host
        tracker.clear()
        tracker.recordFailure(url, IOException("Canceled"))
        assertNull(tracker.checkBlocked(url, "GET"))
    }

    @Test
    fun coolsDownSpecificEndpointOnGoneAndBadGatewayOnly() {
        var now = 5_000L
        val tracker = EndpointCooldownTracker(clockMs = { now })
        val goneUrl = "https://beta.example.com/music/url?foo=1"
        val otherPath = "https://beta.example.com/health"

        tracker.recordHttpStatus(goneUrl, "POST", 410)
        assertNotNull(tracker.checkBlocked("https://beta.example.com/music/url?foo=2", "POST"))
        assertNull(tracker.checkBlocked(goneUrl, "GET"))
        assertNull(tracker.checkBlocked(otherPath, "POST"))

        now += EndpointCooldownTracker.GONE_COOLDOWN_MS
        assertNull(tracker.checkBlocked(goneUrl, "POST"))

        val gwUrl = "http://198.51.100.10/api/music/url?platform=wy"
        tracker.recordHttpStatus(gwUrl, "GET", 502)
        assertNotNull(tracker.checkBlocked(gwUrl, "GET"))

        // Successful response clears both host and endpoint cooldown immediately
        tracker.recordHttpStatus(gwUrl, "GET", 200)
        assertNull(tracker.checkBlocked(gwUrl, "GET"))

        // Regular 4xx responses must not trigger cooldown
        tracker.recordHttpStatus(otherPath, "POST", 404)
        assertNull(tracker.checkBlocked(otherPath, "POST"))
    }

    @Test
    fun clearRemovesAllActiveCooldowns() {
        val tracker = EndpointCooldownTracker(clockMs = { 0L })
        val url = "https://gamma.example.com/music_open_api.php?mid=1"

        tracker.recordFailure(url, UnknownHostException("nxdomain"))
        tracker.recordHttpStatus("https://beta.example.com/music/url", "POST", 410)
        assertNotNull(tracker.checkBlocked(url, "GET"))
        assertNotNull(tracker.checkBlocked("https://beta.example.com/music/url", "POST"))

        tracker.clear()
        assertNull(tracker.checkBlocked(url, "GET"))
        assertNull(tracker.checkBlocked("https://beta.example.com/music/url", "POST"))
    }
}
