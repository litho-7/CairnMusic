package com.litho.cairn.plugin.lx

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.LxPlatformSupport
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import com.litho.cairn.plugin.PluginCryptoBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Session-reusable QuickJS runtime pool for LX Music 2.0 custom audio sources.
 *
 * Fixes two critical defects of naive one-shot VMs:
 * 1. Properly awaits async `lx.send('inited', ...)` handshakes (including async `lx.request` /
 *    `Promise` / `setTimeout` chains) before invoking `request` handlers.
 * 2. Keeps up to [MAX_WARM_SESSIONS] initialized VMs warm across quality fallbacks and
 *    consecutive tracks, while automatically reaping idle VMs after [IDLE_TTL_MS] or
 *    immediately releasing all VMs when UI moves to background (`releaseAll()`).
 */
class LxRuntimePool(
    private val httpClient: OkHttpClient,
    private val idleTtlMs: Long = IDLE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    data class LxScriptInspection(
        val header: LxProtocolParser.LxScriptHeader,
        val platforms: List<LxPlatformSupport>
    )

    private class LxVmSession(
        val pluginId: String,
        val scriptHash: String,
        val quickJs: QuickJs,
        val mutex: Mutex = Mutex(),
        val pendingCalls: ConcurrentHashMap<Int, CompletableDeferred<String>> = ConcurrentHashMap(),
        val nextCallId: AtomicInteger = AtomicInteger(1),
        @Volatile var lastUsedAtMs: Long = 0L,
        @Volatile var inited: Boolean = false
    ) {
        fun close() {
            pendingCalls.values.forEach { it.cancel() }
            pendingCalls.clear()
            runCatching { quickJs.close() }
        }
    }

    private val poolMutex = Mutex()
    private val sessions = LinkedHashMap<String, LxVmSession>(4, 0.75f, true)
    private val poolScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var reaperJob: Job? = null

    suspend fun inspectScript(scriptContent: String): LxScriptInspection = withContext(Dispatchers.IO) {
        val header = LxProtocolParser.parseScriptHeader(scriptContent)
        val session = createAndInitSession(
            pluginId = "__inspect__",
            scriptHash = sha256(scriptContent),
            scriptContent = scriptContent,
            header = header
        )
        try {
            val payloadJson = session.initedPayloadJson
            val parsed = LxProtocolParser.parseInitedPayload(payloadJson)
            if (!parsed.status) {
                throw IllegalStateException(parsed.message ?: "音源初始化失败")
            }
            if (parsed.platforms.isEmpty()) {
                throw IllegalStateException("音源未声明任何支持的平台 (sources 为空)")
            }
            LxScriptInspection(header = header, platforms = parsed.platforms)
        } finally {
            session.session.close()
        }
    }

    suspend fun invokeRequest(
        plugin: InstalledPlugin,
        scriptContent: String,
        platform: String,
        action: String,
        quality: String?,
        musicInfoJson: String,
        precomputedScriptHash: String? = null
    ): String = withContext(Dispatchers.IO) {
        val scriptHash = precomputedScriptHash ?: sha256(scriptContent)
        val session = acquireWarmSession(plugin.id, scriptHash, scriptContent)
        try {
            session.mutex.withLock {
                if (!session.inited) {
                    throw IllegalStateException("LX 会话尚未初始化")
                }
                val callId = session.nextCallId.getAndIncrement()
                val deferred = CompletableDeferred<String>()
                session.pendingCalls[callId] = deferred
                try {
                    val invokeJs = "globalThis.__lxInvokeRequest($callId, " +
                        "${MiniJson.quote(platform)}, " +
                        "${MiniJson.quote(action)}, " +
                        "${MiniJson.quote(quality.orEmpty())}, " +
                        "${MiniJson.quote(musicInfoJson)});"
                    withTimeout(REQUEST_TIMEOUT_MS) {
                        session.quickJs.evaluate<Any?>(invokeJs)
                        deferred.await()
                    }
                } finally {
                    session.pendingCalls.remove(callId)
                }
            }
        } catch (te: TimeoutCancellationException) {
            evict(plugin.id)
            throw IOException("音源解析超时 (${REQUEST_TIMEOUT_MS / 1000}s)", te)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            // Evict corrupted or timed-out VM so the next attempt starts clean
            if (!session.inited) {
                evict(plugin.id)
            }
            throw t
        } finally {
            session.lastUsedAtMs = clockMs()
        }
    }

    suspend fun evict(pluginId: String) {
        val removed = poolMutex.withLock {
            sessions.remove(pluginId)
        }
        removed?.close()
    }

    fun releaseAll() {
        reaperJob?.cancel()
        reaperJob = null
        val snapshot = synchronized(this) {
            // Non-blocking drain via tryLock or fallback: close on poolScope to avoid blocking UI thread
            poolScope.launch {
                val toClose = poolMutex.withLock {
                    val list = sessions.values.toList()
                    sessions.clear()
                    list
                }
                toClose.forEach { it.close() }
            }
        }
        snapshot.hashCode()
    }

    private suspend fun acquireWarmSession(
        pluginId: String,
        scriptHash: String,
        scriptContent: String
    ): LxVmSession {
        val existing = poolMutex.withLock {
            val current = sessions[pluginId]
            if (current != null && current.scriptHash == scriptHash && current.inited) {
                current.lastUsedAtMs = clockMs()
                current
            } else {
                if (current != null) {
                    sessions.remove(pluginId)
                    current.close()
                }
                null
            }
        }
        if (existing != null) {
            ensureReaperRunning()
            return existing
        }

        val header = LxProtocolParser.parseScriptHeader(scriptContent)
        val created = createAndInitSession(pluginId, scriptHash, scriptContent, header).session

        val evicted: LxVmSession? = poolMutex.withLock {
            val raced = sessions[pluginId]
            if (raced != null && raced.scriptHash == scriptHash && raced.inited) {
                created.close()
                raced.lastUsedAtMs = clockMs()
                return@withLock null
            }
            raced?.let {
                sessions.remove(pluginId)
                it.close()
            }
            sessions[pluginId] = created
            if (sessions.size > MAX_WARM_SESSIONS) {
                val eldestKey = sessions.keys.firstOrNull { it != pluginId }
                if (eldestKey != null) sessions.remove(eldestKey) else null
            } else {
                null
            }
        }
        evicted?.close()
        ensureReaperRunning()
        return poolMutex.withLock { sessions[pluginId] } ?: created
    }

    private data class InitResult(
        val session: LxVmSession,
        val initedPayloadJson: String
    )

    private suspend fun createAndInitSession(
        pluginId: String,
        scriptHash: String,
        scriptContent: String,
        header: LxProtocolParser.LxScriptHeader
    ): InitResult {
        val quickJs = QuickJs.create(Dispatchers.IO)
        val session = LxVmSession(
            pluginId = pluginId,
            scriptHash = scriptHash,
            quickJs = quickJs,
            lastUsedAtMs = clockMs()
        )
        try {
            installHostBindings(session)
            quickJs.evaluate<Any?>(LX_BOOTSTRAP_JS)

            val scriptInfoJson = MiniJson.encode(
                linkedMapOf(
                    "name" to header.name,
                    "description" to header.description,
                    "version" to header.version,
                    "author" to header.author,
                    "homepage" to header.homepage
                )
            )
            val callId = session.nextCallId.getAndIncrement()
            val initDeferred = CompletableDeferred<String>()
            session.pendingCalls[callId] = initDeferred
            val payloadJson = try {
                withTimeout(INIT_TIMEOUT_MS) {
                    val bootJs = "globalThis.__lxBootAndAwaitInit($callId, " +
                        "${MiniJson.quote(scriptContent)}, " +
                        "${MiniJson.quote(scriptInfoJson)});"
                    quickJs.evaluate<Any?>(bootJs)
                    initDeferred.await()
                }
            } catch (te: TimeoutCancellationException) {
                throw IOException("音源初始化超时 (${INIT_TIMEOUT_MS / 1000}s)", te)
            } finally {
                session.pendingCalls.remove(callId)
            }
            session.inited = true
            session.lastUsedAtMs = clockMs()
            return InitResult(session, payloadJson)
        } catch (t: Throwable) {
            session.close()
            throw t
        }
    }

    private fun installHostBindings(session: LxVmSession) {
        val qjs = session.quickJs
        qjs.define("console") {
            function("log") { args ->
                CairnLogger.d(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
            function("warn") { args ->
                CairnLogger.w(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
            function("error") { args ->
                CairnLogger.e(TAG, args.joinToString(" ") { it?.toString().orEmpty() })
            }
        }

        qjs.define("__lxHost") {
            function("complete") { args ->
                val callId = (args.getOrNull(0) as? Number)?.toInt() ?: return@function
                val payload = args.getOrNull(1)?.toString() ?: "null"
                session.pendingCalls.remove(callId)?.complete(payload)
            }
            function("fail") { args ->
                val callId = (args.getOrNull(0) as? Number)?.toInt() ?: return@function
                val err = args.getOrNull(1)?.toString() ?: "LX script error"
                session.pendingCalls.remove(callId)?.completeExceptionally(IllegalStateException(err))
            }
        }

        qjs.define("__lxNative") {
            asyncFunction("delay") { args ->
                val ms = ((args.getOrNull(0) as? Number)?.toLong() ?: 0L).coerceIn(0L, 30_000L)
                if (ms > 0L) delay(ms)
            }
            asyncFunction("httpRequest") { args ->
                val url = args.getOrNull(0)?.toString().orEmpty()
                val optionsJson = args.getOrNull(1)?.toString()
                performHttpRequest(url, optionsJson)
            }
            function("hash") { args ->
                val algo = args.getOrNull(0)?.toString().orEmpty()
                val dataHex = args.getOrNull(1)?.toString().orEmpty()
                PluginCryptoBridge.hashHex(algo, dataHex)
            }
            function("aes") { args ->
                val encrypt = args.getOrNull(0) as? Boolean ?: (args.getOrNull(0)?.toString() == "true")
                val mode = args.getOrNull(1)?.toString().orEmpty()
                val padding = args.getOrNull(2)?.toString().orEmpty()
                val keyHex = args.getOrNull(3)?.toString().orEmpty()
                val ivHex = args.getOrNull(4)?.toString()
                val dataHex = args.getOrNull(5)?.toString().orEmpty()
                PluginCryptoBridge.aesHex(encrypt, mode, padding, keyHex, ivHex, dataHex)
            }
            function("rsaEncryptHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                val publicKey = args.getOrNull(1)?.toString().orEmpty()
                val padding = args.getOrNull(2)?.toString() ?: "NoPadding"
                PluginCryptoBridge.rsaEncryptHex(dataHex, publicKey, padding)
            }
            function("randomBytesHex") { args ->
                val size = (args.getOrNull(0) as? Number)?.toInt() ?: 16
                PluginCryptoBridge.randomBytesHex(size)
            }
            function("zlibInflateHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.zlibInflateHex(dataHex)
            }
            function("zlibDeflateHex") { args ->
                val dataHex = args.getOrNull(0)?.toString().orEmpty()
                PluginCryptoBridge.zlibDeflateHex(dataHex)
            }
        }
    }

    private fun ensureReaperRunning() {
        if (reaperJob?.isActive == true) return
        reaperJob = poolScope.launch {
            while (isActive) {
                delay(REAP_CHECK_INTERVAL_MS)
                val now = clockMs()
                val expired = poolMutex.withLock {
                    val toRemove = sessions.entries
                        .filter { (_, session) ->
                            !session.mutex.isLocked && (now - session.lastUsedAtMs) >= idleTtlMs
                        }
                        .map { it.key }
                    val removedList = toRemove.mapNotNull { sessions.remove(it) }
                    removedList
                }
                expired.forEach { it.close() }
                val empty = poolMutex.withLock { sessions.isEmpty() }
                if (empty) break
            }
        }
    }

    private suspend fun performHttpRequest(url: String, optionsJson: String?): String =
        withContext(Dispatchers.IO) {
            when (val check = NetworkUrlValidator.validateUrl(url)) {
                is NetworkUrlValidator.ValidationResult.Blocked -> {
                    return@withContext MiniJson.encode(
                        linkedMapOf(
                            "status" to 0,
                            "statusText" to "",
                            "ok" to false,
                            "url" to url,
                            "headers" to emptyMap<String, String>(),
                            "error" to check.reason,
                            "body" to ""
                        )
                    )
                }
                is NetworkUrlValidator.ValidationResult.Allowed -> Unit
            }

            val options = optionsJson?.takeIf { it.isNotBlank() }?.let(MiniJson::parseObject)
            val method = options?.str("method")
                ?.uppercase()
                ?.takeIf { it in SUPPORTED_HTTP_METHODS }
                ?: "GET"

            val builder = Request.Builder().url(url)
            val headersObj = options?.obj("headers")
            var explicitContentType: String? = null
            headersObj?.map?.forEach { (key, value) ->
                val strVal = when (value) {
                    is MiniJson.JsonStr -> value.value
                    is MiniJson.JsonNum -> value.raw
                    is MiniJson.JsonBool -> value.value.toString()
                    else -> ""
                }
                if (strVal.isNotEmpty()) {
                    builder.header(key, strVal)
                    if (key.equals("Content-Type", ignoreCase = true)) {
                        explicitContentType = strVal
                    }
                }
            }

            if (method == "POST" || method == "PUT" || method == "PATCH" || method == "DELETE") {
                val bodyStr = options?.str("body")
                if (bodyStr != null) {
                    val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                    builder.method(method, bodyStr.toRequestBody(mediaType))
                } else if (method != "DELETE") {
                    val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                    builder.method(method, "".toRequestBody(mediaType))
                } else {
                    builder.method(method, null)
                }
            } else if (method == "HEAD") {
                builder.head()
            } else {
                builder.get()
            }

            runCatching {
                httpClient.newCall(builder.build()).execute().use { response ->
                    val responseBody = readCappedBody(response)
                    val resHeaders = LinkedHashMap<String, Any>()
                    for ((name, values) in response.headers.toMultimap()) {
                        val lower = name.lowercase()
                        if (lower == "set-cookie" && values.size > 1) {
                            resHeaders[lower] = values
                        } else {
                            resHeaders[lower] = values.joinToString(", ")
                        }
                    }
                    MiniJson.encode(
                        linkedMapOf(
                            "status" to response.code,
                            "statusText" to response.message,
                            "ok" to response.isSuccessful,
                            "url" to response.request.url.toString(),
                            "headers" to resHeaders,
                            "body" to responseBody
                        )
                    )
                }
            }.getOrElse { ex ->
                MiniJson.encode(
                    linkedMapOf(
                        "status" to 0,
                        "statusText" to "",
                        "ok" to false,
                        "url" to url,
                        "headers" to emptyMap<String, String>(),
                        "error" to (ex.message ?: "Network error"),
                        "body" to ""
                    )
                )
            }
        }

    private fun readCappedBody(response: okhttp3.Response): String {
        val body = response.body ?: return ""
        val source = body.source()
        source.request(MAX_HTTP_RESPONSE_BYTES + 1L)
        val buffer = source.buffer
        val count = minOf(buffer.size, MAX_HTTP_RESPONSE_BYTES.toLong())
        return String(buffer.readByteArray(count), Charsets.UTF_8)
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_DIGITS[v ushr 4])
                append(HEX_DIGITS[v and 0x0F])
            }
        }
    }

    companion object {
        private const val TAG = "CairnLxQuickJs"
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val INIT_TIMEOUT_MS = 15_000L
        private const val REQUEST_TIMEOUT_MS = 12_000L
        private const val IDLE_TTL_MS = 120_000L
        private const val REAP_CHECK_INTERVAL_MS = 30_000L
        private const val MAX_WARM_SESSIONS = 3
        private const val MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024
        private val SUPPORTED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
    }
}
