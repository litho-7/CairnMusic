package com.litho.cairn.plugin

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException

/**
 * SSRF and local-network access guard for `full` flavor networking.
 * Blocks non-HTTP(S) schemes, local/private hostnames, non-canonical IP encodings,
 * and resolved private/loopback/link-local/CGNAT/ULA/multicast IP addresses.
 */
object NetworkUrlValidator {

    sealed class ValidationResult {
        data class Allowed(val url: String) : ValidationResult()
        data class Blocked(val reason: String) : ValidationResult()
    }

    private val blockedExactHosts = setOf(
        "localhost",
        "localhost.localdomain",
        "ip6-localhost",
        "ip6-loopback"
    )

    private val blockedSuffixes = listOf(
        ".localhost",
        ".local",
        ".lan",
        ".home",
        ".internal",
        ".arpa",
        ".localdomain"
    )

    fun validateUrl(rawUrl: String): ValidationResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return ValidationResult.Blocked("Empty URL")
        }

        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) {
            return ValidationResult.Blocked("Missing URL scheme")
        }
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (scheme != "http" && scheme != "https") {
            return ValidationResult.Blocked("Unsupported URL scheme: $scheme")
        }

        val host = extractHost(trimmed)
            ?.trimEnd('.')
            ?.lowercase()
            .orEmpty()
        if (host.isEmpty()) {
            return ValidationResult.Blocked("Missing URL host")
        }

        if (host in blockedExactHosts || blockedSuffixes.any { host.endsWith(it) }) {
            return ValidationResult.Blocked("Local or internal hostname is blocked: $host")
        }

        // Check literal IPv4 / non-canonical IPv4 (decimal, hex, octal)
        val ipv4Bytes = parseIpv4LiteralOrNumeric(host)
        if (ipv4Bytes != null) {
            if (isBlockedIpv4Bytes(ipv4Bytes)) {
                return ValidationResult.Blocked("Private or loopback IPv4 address is blocked: $host")
            }
            return ValidationResult.Allowed(trimmed)
        }

        // Check literal IPv6 (including IPv4-mapped ::ffff:127.0.0.1)
        if (host.contains(':')) {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
                ?: return ValidationResult.Blocked("Invalid IPv6 literal: $host")
            if (isBlockedAddress(addr)) {
                return ValidationResult.Blocked("Private or loopback IPv6 address is blocked: $host")
            }
            return ValidationResult.Allowed(trimmed)
        }

        // Reject single-label hostnames without a dot (e.g. http://intranet/api)
        if (!host.contains('.')) {
            return ValidationResult.Blocked("Single-label hostname is blocked: $host")
        }

        return ValidationResult.Allowed(trimmed)
    }

    fun isBlockedAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        return when (addr) {
            is Inet4Address -> isBlockedIpv4Bytes(addr.address)
            is Inet6Address -> isBlockedIpv6Bytes(addr.address)
            else -> true
        }
    }

    fun createSafeDns(): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            when (val hostCheck = validateUrl("https://$hostname/")) {
                is ValidationResult.Blocked -> throw UnknownHostException(hostCheck.reason)
                is ValidationResult.Allowed -> Unit
            }
            val resolved = Dns.SYSTEM.lookup(hostname)
            for (addr in resolved) {
                if (isBlockedAddress(addr)) {
                    throw UnknownHostException("Blocked resolved private/internal address for $hostname")
                }
            }
            return resolved
        }
    }

    fun createSafeInterceptor(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        when (val result = validateUrl(request.url.toString())) {
            is ValidationResult.Blocked -> throw IOException("Blocked network request: ${result.reason}")
            is ValidationResult.Allowed -> chain.proceed(request)
        }
    }

    private fun extractHost(rawUrl: String): String? {
        val schemeIdx = rawUrl.indexOf("://")
        if (schemeIdx < 0) return null
        val afterStart = schemeIdx + 3
        val len = rawUrl.length
        var authEnd = len
        var hasAtOrBackslash = false
        for (i in afterStart until len) {
            when (rawUrl[i]) {
                '/', '?', '#' -> {
                    authEnd = i
                    break
                }
                '@', '\\' -> hasAtOrBackslash = true
            }
        }
        if (hasAtOrBackslash) {
            val uriHost = runCatching { URI(rawUrl).host }.getOrNull()
            if (!uriHost.isNullOrBlank()) {
                return stripBrackets(uriHost)
            }
        }
        val authority = rawUrl.substring(afterStart, authEnd)
        val hostPort = if (hasAtOrBackslash) authority.substringAfterLast('@') else authority
        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            if (closeIdx > 1) return hostPort.substring(1, closeIdx)
        }
        val colonIdx = hostPort.indexOf(':')
        return if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
    }

    private fun stripBrackets(host: String): String {
        return if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host.substring(1, host.length - 1)
        } else {
            host
        }
    }

    private fun parseIpv4LiteralOrNumeric(host: String): ByteArray? {
        if (host.isEmpty()) return null

        // Single integer form (decimal, hex 0x..., or octal 0...)
        if (!host.contains('.')) {
            val value = parseUnsignedIpPart(host) ?: return null
            if (value < 0L || value > 0xFFFFFFFFL) return null
            return byteArrayOf(
                ((value ushr 24) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
        }

        val parts = host.split('.')
        if (parts.size !in 2..4) return null
        val parsed = LongArray(parts.size)
        for (i in parts.indices) {
            val part = parts[i]
            if (part.isEmpty()) return null
            val v = parseUnsignedIpPart(part) ?: return null
            parsed[i] = v
        }

        return when (parts.size) {
            2 -> {
                if (parsed[0] > 0xFFL || parsed[1] > 0xFFFFFFL) return null
                byteArrayOf(
                    parsed[0].toByte(),
                    ((parsed[1] ushr 16) and 0xFF).toByte(),
                    ((parsed[1] ushr 8) and 0xFF).toByte(),
                    (parsed[1] and 0xFF).toByte()
                )
            }
            3 -> {
                if (parsed[0] > 0xFFL || parsed[1] > 0xFFL || parsed[2] > 0xFFFFL) return null
                byteArrayOf(
                    parsed[0].toByte(),
                    parsed[1].toByte(),
                    ((parsed[2] ushr 8) and 0xFF).toByte(),
                    (parsed[2] and 0xFF).toByte()
                )
            }
            4 -> {
                if (parsed.any { it > 0xFFL }) return null
                byteArrayOf(
                    parsed[0].toByte(),
                    parsed[1].toByte(),
                    parsed[2].toByte(),
                    parsed[3].toByte()
                )
            }
            else -> null
        }
    }

    private fun parseUnsignedIpPart(token: String): Long? {
        if (token.isEmpty()) return null
        return when {
            token.startsWith("0x", ignoreCase = true) -> {
                val hex = token.substring(2)
                if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) null
                else hex.toLongOrNull(16)
            }
            token.length > 1 && token.startsWith("0") -> {
                if (!token.all { it in '0'..'7' }) null
                else token.toLongOrNull(8)
            }
            else -> {
                if (!token.all { it in '0'..'9' }) null
                else token.toLongOrNull(10)
            }
        }
    }

    private fun isBlockedIpv4Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return true
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF

        return when {
            b0 == 0 -> true // 0.0.0.0/8 ("this" network)
            b0 == 10 -> true // 10.0.0.0/8 (RFC1918)
            b0 == 100 && b1 in 64..127 -> true // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> true // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 (link-local)
            b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12 (RFC1918)
            b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (RFC1918)
            b0 == 192 && b1 == 0 -> true // 192.0.0.0/24 & TEST-NET-1
            b0 in 224..255 -> true // Multicast & reserved 240.0.0.0/4
            else -> false
        }
    }

    private fun isBlockedIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return true

        // :: (unspecified) or ::1 (loopback)
        val allZeroPrefix15 = (0 until 15).all { bytes[it].toInt() == 0 }
        if (allZeroPrefix15 && (bytes[15].toInt() == 0 || bytes[15].toInt() == 1)) {
            return true
        }

        // IPv4-mapped IPv6 ::ffff:0:0/96 or IPv4-compatible ::0:0/96
        val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        val isIpv4Compatible = (0 until 12).all { bytes[it].toInt() == 0 }
        if (isIpv4Mapped || isIpv4Compatible) {
            val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
            return isBlockedIpv4Bytes(v4)
        }

        val firstByte = bytes[0].toInt() and 0xFF
        val secondByte = bytes[1].toInt() and 0xFF
        // fc00::/7 Unique Local Addresses
        if ((firstByte and 0xFE) == 0xFC) return true
        // fe80::/10 Link-local
        if (firstByte == 0xFE && (secondByte and 0xC0) == 0x80) return true
        // ff00::/8 Multicast
        if (firstByte == 0xFF) return true

        return false
    }
}
