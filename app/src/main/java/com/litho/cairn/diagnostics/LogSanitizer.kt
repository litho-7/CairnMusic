package com.litho.cairn.diagnostics

/**
 * Redacts credentials, tokens, cookies, and auth headers before logs or crash bundles are persisted.
 */
object LogSanitizer {

    private const val REDACTED = "<redacted>"

    private val headerRegex = Regex(
        pattern = """(?i)\b(authorization|proxy-authorization|cookie|set-cookie|x-api-key)\s*[:=]\s*([^\r\n,;]+)""",
    )

    private val bearerRegex = Regex(
        pattern = """(?i)\bbearer\s+[A-Za-z0-9\-._~+/]+=*"""
    )

    private val queryParamRegex = Regex(
        pattern = """([?&](?:token|access_token|auth|apikey|api_key|key|secret|password|passwd|sign|sig|cookie)=)([^&#\s]+)"""
        , option = RegexOption.IGNORE_CASE
    )

    private val kvSecretRegex = Regex(
        pattern = """(?i)\b(token|access_token|api_key|apikey|secret|password|cookie)\s*=\s*([^\s,;'"`]+)"""
    )

    fun sanitize(input: String): String {
        if (input.isEmpty()) return input
        val hasColonOrEq = input.indexOf(':') >= 0 || input.indexOf('=') >= 0
        val hasBearer = input.indexOf("bearer", ignoreCase = true) >= 0
        if (!hasColonOrEq && !hasBearer) return input

        var out = input
        if (hasColonOrEq) {
            out = headerRegex.replace(out) { match ->
                "${match.groupValues[1]}: $REDACTED"
            }
        }
        if (hasBearer) {
            out = bearerRegex.replace(out, "Bearer $REDACTED")
        }
        if (input.indexOf('=') >= 0) {
            if (input.indexOf('?') >= 0 || input.indexOf('&') >= 0) {
                out = queryParamRegex.replace(out) { match ->
                    "${match.groupValues[1]}$REDACTED"
                }
            }
            out = kvSecretRegex.replace(out) { match ->
                "${match.groupValues[1]}=$REDACTED"
            }
        }
        return out
    }

    fun truncate(input: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (input.length <= maxChars) return input
        return input.take(maxChars) + "...(truncated ${input.length - maxChars} chars)"
    }
}
