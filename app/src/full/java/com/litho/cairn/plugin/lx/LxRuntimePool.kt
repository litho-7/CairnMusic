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
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

class LxRequestTimeoutException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/** Per-host/endpoint failure cooldown tracker for LX plugin HTTP calls. */
internal class EndpointCooldownTracker(
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val cooldowns = ConcurrentHashMap<String, Long>()

    fun checkBlocked(url: String, method: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        val now = clockMs()
        val host = parsed.host.lowercase()
        val hostKey = "$HOST_PREFIX$host"
        if (isActiveAndPrune(hostKey, now)) {
            return "Host unreachable (cooldown)"
        }
        val endpointKey = "$ENDPOINT_PREFIX${method.uppercase()}:$host:${parsed.encodedPath}"
        if (isActiveAndPrune(endpointKey, now)) {
            return "Endpoint unavailable (cooldown)"
        }
        return null
    }

    fun recordFailure(url: String, error: Throwable) {
        val parsed = url.toHttpUrlOrNull() ?: return
        val durationMs = when (error) {
            is UnknownHostException -> DNS_COOLDOWN_MS
            is ConnectException,
            is SSLException,
            is SocketTimeoutException,
            is InterruptedIOException -> NETWORK_COOLDOWN_MS
            else -> return
        }
        putCooldown("$HOST_PREFIX${parsed.host.lowercase()}", durationMs)
    }

    fun recordHttpStatus(url: String, method: String, statusCode: Int) {
        val parsed = url.toHttpUrlOrNull() ?: return
        val host = parsed.host.lowercase()
        val hostKey = "$HOST_PREFIX$host"
        val endpointKey = "$ENDPOINT_PREFIX${method.uppercase()}:$host:${parsed.encodedPath}"
        when (statusCode) {
            in 200..399 -> {
                cooldowns.remove(hostKey)
                cooldowns.remove(endpointKey)
            }
            410 -> {
                cooldowns.remove(hostKey)
                putCooldown(endpointKey, GONE_COOLDOWN_MS)
            }
            502, 503, 504 -> {
                cooldowns.remove(hostKey)
                putCooldown(endpointKey, BAD_GATEWAY_COOLDOWN_MS)
            }
            else -> {
                cooldowns.remove(hostKey)
            }
        }
    }

    fun clear() {
        cooldowns.clear()
    }

    private fun isActiveAndPrune(key: String, now: Long): Boolean {
        val until = cooldowns[key] ?: return false
        if (until > now) return true
        cooldowns.remove(key, until)
        return false
    }

    private fun putCooldown(key: String, durationMs: Long) {
        val now = clockMs()
        if (cooldowns.size >= MAX_ENTRIES) {
            val expiredKeys = cooldowns.entries
                .filter { it.value <= now }
                .map { it.key }
            expiredKeys.forEach { cooldowns.remove(it) }
            if (cooldowns.size >= MAX_ENTRIES) {
                cooldowns.clear()
            }
        }
        cooldowns[key] = now + durationMs
    }

    companion object {
        private const val HOST_PREFIX = "h:"
        private const val ENDPOINT_PREFIX = "e:"
        private const val MAX_ENTRIES = 256
        internal const val DNS_COOLDOWN_MS = 120_000L
        internal const val NETWORK_COOLDOWN_MS = 90_000L
        internal const val BAD_GATEWAY_COOLDOWN_MS = 60_000L
        internal const val GONE_COOLDOWN_MS = 300_000L
    }
}

/** Reusable QuickJS pool that awaits async `inited` handshakes and reaps idle VMs. */
class LxRuntimePool(
    private val httpClient: OkHttpClient,
    private val idleTtlMs: Long = IDLE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    data class LxScriptInspection(
        val header: LxProtocolParser.LxScriptHeader,
        val platforms: List<LxPlatformSupport>
    )

    private class ActiveHttpHandle {
        val canceled = AtomicBoolean(false)
        @Volatile var call: Call? = null

        fun cancel() {
            canceled.set(true)
            call?.cancel()
        }
    }

    private class ActiveTimer(
        val durationMs: Long,
        val signal: CompletableDeferred<Boolean> = CompletableDeferred()
    )

    private class LxVmSession(
        val pluginId: String,
        val scriptHash: String,
        val jsExecutor: ExecutorService,
        val jsDispatcher: ExecutorCoroutineDispatcher,
        val quickJs: QuickJs,
        val mutex: Mutex = Mutex(),
        val pendingCalls: ConcurrentHashMap<Int, CompletableDeferred<String>> = ConcurrentHashMap(),
        val activeHttpCalls: ConcurrentHashMap<Int, ActiveHttpHandle> = ConcurrentHashMap(),
        val activeTimers: ConcurrentHashMap<Int, ActiveTimer> = ConcurrentHashMap(),
        val nextCallId: AtomicInteger = AtomicInteger(1),
        val nextSyntheticId: AtomicInteger = AtomicInteger(-1),
        val drainTimerTicks: AtomicInteger = AtomicInteger(0),
        val closed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var lastUsedAtMs: Long = 0L,
        @Volatile var inited: Boolean = false
    ) {
        /**
         * Unwinds dangling timers and background/losing HTTP calls once no host call awaits a
         * result so QuickJS's `evaluate()` (`awaitAsyncJobs()`) returns immediately.
         *
         * Short timers (e.g. retry backoffs inside a script's init/update promise that later
         * requests `await`) are fast-fired (within a small budget) so awaited script promises
         * settle cleanly instead of deadlocking subsequent requests, while long polling timers
         * and race timeouts are silently canceled.
         */
        fun cancelBackgroundWork(allowShortFastFire: Boolean = true) {
            val timers = activeTimers.values.toList()
            activeTimers.clear()
            timers.forEach { timer ->
                val fastFire = allowShortFastFire &&
                    !closed.get() &&
                    timer.durationMs <= SHORT_DRAIN_DELAY_MS &&
                    drainTimerTicks.incrementAndGet() <= MAX_DRAIN_TIMER_TICKS
                timer.signal.complete(fastFire)
            }

            val calls = activeHttpCalls.values.toList()
            activeHttpCalls.clear()
            calls.forEach { it.cancel() }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            inited = false
            cancelBackgroundWork(allowShortFastFire = false)
            pendingCalls.values.forEach { it.cancel() }
            pendingCalls.clear()
            // Always free QuickJS native runtime on its own dedicated single OS thread to avoid
            // use-after-free SIGSEGV races with in-flight evaluate() or async Promise continuations.
            runCatching {
                jsExecutor.execute {
                    runCatching { quickJs.close() }
                    runCatching { jsDispatcher.close() }
                    runCatching { jsExecutor.shutdown() }
                }
            }.onFailure {
                runCatching { jsDispatcher.close() }
                runCatching { jsExecutor.shutdown() }
            }
        }
    }

    private val pluginHttpClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(HTTP_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(HTTP_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(HTTP_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val cooldownTracker = EndpointCooldownTracker(clockMs)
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
                if (session.closed.get() || !session.inited) {
                    throw IllegalStateException("LX 会话尚未初始化或已关闭")
                }
                val callId = session.nextCallId.getAndIncrement()
                val deferred = CompletableDeferred<String>()
                session.drainTimerTicks.set(0)
                session.pendingCalls[callId] = deferred
                try {
                    val invokeJs = "globalThis.__lxInvokeRequest($callId, " +
                        "${MiniJson.quote(platform)}, " +
                        "${MiniJson.quote(action)}, " +
                        "${MiniJson.quote(quality.orEmpty())}, " +
                        "${MiniJson.quote(musicInfoJson)});"
                    withTimeout(REQUEST_TIMEOUT_MS) {
                        withContext(session.jsDispatcher) {
                            if (session.closed.get()) throw CancellationException("LX session closed")
                            session.quickJs.evaluate<Any?>(invokeJs)
                        }
                        deferred.await()
                    }
                } finally {
                    session.pendingCalls.remove(callId)
                    if (session.pendingCalls.isEmpty()) {
                        session.cancelBackgroundWork()
                    }
                }
            }
        } catch (te: TimeoutCancellationException) {
            evict(plugin.id)
            throw LxRequestTimeoutException("音源解析超时 (${REQUEST_TIMEOUT_MS / 1000}s)", te)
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

    fun clearCooldowns() {
        cooldownTracker.clear()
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
        val jsExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cairn-lx-qjs").apply { isDaemon = true }
        }
        val jsDispatcher = jsExecutor.asCoroutineDispatcher()
        val quickJs = try {
            withContext(jsDispatcher) { QuickJs.create(jsDispatcher) }
        } catch (t: Throwable) {
            runCatching { jsDispatcher.close() }
            runCatching { jsExecutor.shutdown() }
            throw t
        }
        val session = LxVmSession(
            pluginId = pluginId,
            scriptHash = scriptHash,
            jsExecutor = jsExecutor,
            jsDispatcher = jsDispatcher,
            quickJs = quickJs,
            lastUsedAtMs = clockMs()
        )
        try {
            withContext(jsDispatcher) {
                installHostBindings(session)
                quickJs.evaluate<Any?>(LX_BOOTSTRAP_JS)
            }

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
            session.drainTimerTicks.set(0)
            session.pendingCalls[callId] = initDeferred
            val payloadJson = try {
                withTimeout(INIT_TIMEOUT_MS) {
                    val bootJs = "globalThis.__lxBootAndAwaitInit($callId, " +
                        "${MiniJson.quote(scriptContent)}, " +
                        "${MiniJson.quote(scriptInfoJson)});"
                    withContext(jsDispatcher) {
                        quickJs.evaluate<Any?>(bootJs)
                    }
                    initDeferred.await()
                }
            } catch (te: TimeoutCancellationException) {
                throw IOException("音源初始化超时 (${INIT_TIMEOUT_MS / 1000}s)", te)
            } finally {
                session.pendingCalls.remove(callId)
                if (session.pendingCalls.isEmpty()) {
                    session.cancelBackgroundWork()
                }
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
                if (session.pendingCalls.isEmpty()) {
                    session.cancelBackgroundWork()
                }
            }
            function("fail") { args ->
                val callId = (args.getOrNull(0) as? Number)?.toInt() ?: return@function
                val err = args.getOrNull(1)?.toString() ?: "LX script error"
                session.pendingCalls.remove(callId)?.completeExceptionally(IllegalStateException(err))
                if (session.pendingCalls.isEmpty()) {
                    session.cancelBackgroundWork()
                }
            }
        }

        qjs.define("__lxNative") {
            asyncFunction("delay") { args ->
                if (session.closed.get()) return@asyncFunction false
                val rawTimerId = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                val timerId = if (rawTimerId > 0) rawTimerId else session.nextSyntheticId.getAndDecrement()
                val rawMs = ((args.getOrNull(1) as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
                if (session.pendingCalls.isEmpty()) {
                    // During post-call QuickJS drain, fast-fire bounded short sleeps so retry/mutex
                    // promises finish cleanly, while dropping long pollers and race timeouts.
                    return@asyncFunction rawMs <= SHORT_DRAIN_DELAY_MS &&
                        session.drainTimerTicks.incrementAndGet() <= MAX_DRAIN_TIMER_TICKS
                }
                val ms = rawMs.coerceAtMost(REQUEST_TIMEOUT_MS)
                if (ms <= 0L) {
                    return@asyncFunction !session.closed.get()
                }
                val newTimer = ActiveTimer(durationMs = rawMs)
                val existing = session.activeTimers.putIfAbsent(timerId, newTimer)
                if (existing != null && existing.signal.isCompleted) {
                    session.activeTimers.remove(timerId, existing)
                    return@asyncFunction existing.signal.await() && !session.closed.get()
                }
                val timer = existing ?: newTimer
                if (session.closed.get()) {
                    session.activeTimers.remove(timerId, timer)
                    return@asyncFunction false
                }
                if (session.pendingCalls.isEmpty()) {
                    session.activeTimers.remove(timerId, timer)
                    return@asyncFunction rawMs <= SHORT_DRAIN_DELAY_MS &&
                        session.drainTimerTicks.incrementAndGet() <= MAX_DRAIN_TIMER_TICKS
                }
                try {
                    val signalResult = withTimeoutOrNull(ms) {
                        timer.signal.await()
                    }
                    if (signalResult != null) {
                        signalResult && !session.closed.get()
                    } else {
                        !session.closed.get() && session.pendingCalls.isNotEmpty()
                    }
                } finally {
                    session.activeTimers.remove(timerId, timer)
                }
            }
            function("cancelDelay") { args ->
                val timerId = (args.getOrNull(0) as? Number)?.toInt() ?: return@function
                val canceled = ActiveTimer(durationMs = Long.MAX_VALUE, signal = CompletableDeferred(false))
                session.activeTimers.putIfAbsent(timerId, canceled)?.signal?.complete(false)
            }
            asyncFunction("httpRequest") { args ->
                val url = args.getOrNull(1)?.toString().orEmpty()
                if (session.closed.get() || session.pendingCalls.isEmpty()) {
                    return@asyncFunction encodeHttpError(url, "Canceled")
                }
                val reqId = (args.getOrNull(0) as? Number)?.toInt() ?: 0
                val optionsJson = args.getOrNull(2)?.toString()
                performHttpRequest(session, reqId, url, optionsJson)
            }
            function("cancelHttp") { args ->
                val reqId = (args.getOrNull(0) as? Number)?.toInt() ?: return@function
                val canceledHandle = ActiveHttpHandle().apply { cancel() }
                session.activeHttpCalls.putIfAbsent(reqId, canceledHandle)?.cancel()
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

    private suspend fun performHttpRequest(
        session: LxVmSession,
        reqId: Int,
        url: String,
        optionsJson: String?
    ): String =
        withContext(Dispatchers.IO) {
            when (val check = NetworkUrlValidator.validateUrl(url)) {
                is NetworkUrlValidator.ValidationResult.Blocked -> {
                    return@withContext encodeHttpError(url, check.reason)
                }
                is NetworkUrlValidator.ValidationResult.Allowed -> Unit
            }

            val options = optionsJson?.takeIf { it.isNotBlank() }?.let(MiniJson::parseObject)
            val method = options?.str("method")
                ?.uppercase()
                ?.takeIf { it in SUPPORTED_HTTP_METHODS }
                ?: "GET"

            cooldownTracker.checkBlocked(url, method)?.let { reason ->
                return@withContext encodeHttpError(url, reason)
            }

            val effectiveReqId = if (reqId > 0) reqId else session.nextSyntheticId.getAndDecrement()
            val newHandle = ActiveHttpHandle()
            val handle = session.activeHttpCalls.putIfAbsent(effectiveReqId, newHandle) ?: newHandle

            try {
                if (handle.canceled.get() || session.closed.get() || session.pendingCalls.isEmpty()) {
                    return@withContext encodeHttpError(url, "Canceled")
                }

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

                val requestedTimeoutMs = options?.long("timeout") ?: 0L
                val disableRedirects = options?.long("followMax") == 0L
                val needsCustomClient = (requestedTimeoutMs > 0L && requestedTimeoutMs < HTTP_CALL_TIMEOUT_MS) ||
                    disableRedirects
                val callClient = if (needsCustomClient) {
                    val clientBuilder = pluginHttpClient.newBuilder()
                    if (requestedTimeoutMs > 0L && requestedTimeoutMs < HTTP_CALL_TIMEOUT_MS) {
                        val clamped = requestedTimeoutMs.coerceIn(HTTP_MIN_CALL_TIMEOUT_MS, HTTP_CALL_TIMEOUT_MS)
                        clientBuilder
                            .connectTimeout(minOf(HTTP_CONNECT_TIMEOUT_MS, clamped), TimeUnit.MILLISECONDS)
                            .readTimeout(minOf(HTTP_READ_TIMEOUT_MS, clamped), TimeUnit.MILLISECONDS)
                            .callTimeout(clamped, TimeUnit.MILLISECONDS)
                    }
                    if (disableRedirects) {
                        clientBuilder
                            .followRedirects(false)
                            .followSslRedirects(false)
                    }
                    clientBuilder.build()
                } else {
                    pluginHttpClient
                }

                val call = callClient.newCall(builder.build())
                handle.call = call
                if (handle.canceled.get() || session.closed.get() || session.pendingCalls.isEmpty()) {
                    call.cancel()
                    return@withContext encodeHttpError(url, "Canceled")
                }

                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        handle.cancel()
                        call.cancel()
                    }
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            val callerCanceled = handle.canceled.get() ||
                                cont.isCancelled ||
                                session.closed.get() ||
                                session.pendingCalls.isEmpty()
                            if (!callerCanceled) {
                                cooldownTracker.recordFailure(url, e)
                            }
                            if (cont.isActive) {
                                val message = if (callerCanceled) "Canceled" else (e.message ?: "Network error")
                                cont.resume(encodeHttpError(url, message))
                            }
                        }

                        override fun onResponse(call: Call, response: Response) {
                            response.use { resp ->
                                if (handle.canceled.get() ||
                                    cont.isCancelled ||
                                    session.closed.get() ||
                                    session.pendingCalls.isEmpty()
                                ) {
                                    if (cont.isActive) {
                                        cont.resume(encodeHttpError(url, "Canceled"))
                                    }
                                    return
                                }
                                cooldownTracker.recordHttpStatus(url, method, resp.code)
                                val encoded = runCatching {
                                    val responseBody = readCappedBody(resp)
                                    val resHeaders = LinkedHashMap<String, Any>()
                                    for ((name, values) in resp.headers.toMultimap()) {
                                        val lower = name.lowercase()
                                        if (lower == "set-cookie" && values.size > 1) {
                                            resHeaders[lower] = values
                                        } else {
                                            resHeaders[lower] = values.joinToString(", ")
                                        }
                                    }
                                    MiniJson.encode(
                                        linkedMapOf(
                                            "status" to resp.code,
                                            "statusText" to resp.message,
                                            "ok" to resp.isSuccessful,
                                            "url" to resp.request.url.toString(),
                                            "headers" to resHeaders,
                                            "body" to responseBody
                                        )
                                    )
                                }.getOrElse { ex ->
                                    if (ex is IOException &&
                                        !handle.canceled.get() &&
                                        !cont.isCancelled &&
                                        !session.closed.get() &&
                                        session.pendingCalls.isNotEmpty()
                                    ) {
                                        cooldownTracker.recordFailure(url, ex)
                                    }
                                    encodeHttpError(url, ex.message ?: "Network error")
                                }
                                if (cont.isActive) {
                                    cont.resume(encoded)
                                }
                            }
                        }
                    })
                }
            } finally {
                session.activeHttpCalls.remove(effectiveReqId, handle)
            }
        }

    private fun encodeHttpError(url: String, errorMessage: String): String {
        return MiniJson.encode(
            linkedMapOf(
                "status" to 0,
                "statusText" to "",
                "ok" to false,
                "url" to url,
                "headers" to emptyMap<String, String>(),
                "error" to errorMessage,
                "body" to ""
            )
        )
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
        private const val REQUEST_TIMEOUT_MS = 18_000L
        private const val SHORT_DRAIN_DELAY_MS = 2_000L
        private const val MAX_DRAIN_TIMER_TICKS = 8
        private const val HTTP_MIN_CALL_TIMEOUT_MS = 1_000L
        private const val HTTP_CONNECT_TIMEOUT_MS = 4_000L
        private const val HTTP_READ_TIMEOUT_MS = 6_000L
        private const val HTTP_WRITE_TIMEOUT_MS = 4_000L
        private const val HTTP_CALL_TIMEOUT_MS = 7_000L
        private const val IDLE_TTL_MS = 45_000L
        private const val REAP_CHECK_INTERVAL_MS = 15_000L
        private const val MAX_WARM_SESSIONS = 1
        private const val MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024
        private val SUPPORTED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
    }
}
