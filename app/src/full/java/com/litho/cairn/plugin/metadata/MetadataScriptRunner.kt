package com.litho.cairn.plugin.metadata

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import com.litho.cairn.diagnostics.CairnLogger
import com.litho.cairn.diagnostics.LogSanitizer
import com.litho.cairn.plugin.MiniJson
import com.litho.cairn.plugin.NetworkUrlValidator
import com.litho.cairn.plugin.PluginCryptoBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Sandboxed QuickJS runner for user-supplied metadata parser scripts.
 * Injects card-local default headers (such as Cookie/Referer/Token) only into that card's own
 * fetch requests, validates all URLs via [NetworkUrlValidator], and sanitizes console output.
 */
class MetadataScriptRunner(
    private val httpClient: OkHttpClient
) {
    suspend fun invoke(
        config: MetadataServiceConfig,
        functionName: String,
        argsJson: List<String>
    ): String = withContext(Dispatchers.IO) {
        val script = config.script.trim()
        if (script.isEmpty()) return@withContext "null"

        // Pin each QuickJS runtime strictly to a single dedicated OS thread so native JSRuntime
        // calls, async Promise continuations, and close() can never race across Dispatchers.IO threads.
        val jsExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cairn-meta-qjs").apply { isDaemon = true }
        }
        val jsDispatcher = jsExecutor.asCoroutineDispatcher()
        val closed = AtomicBoolean(false)
        val resultDeferred = CompletableDeferred<String>()
        val activeCalls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())
        var quickJs: QuickJs? = null
        try {
            val runtime = withContext(jsDispatcher) {
                QuickJs.create(jsDispatcher).also { qjs ->
                    quickJs = qjs
                    qjs.define("console") {
                        function("log") { args ->
                            CairnLogger.d(TAG, LogSanitizer.sanitize(args.joinToString(" ") { it?.toString().orEmpty() }))
                        }
                        function("warn") { args ->
                            CairnLogger.w(TAG, LogSanitizer.sanitize(args.joinToString(" ") { it?.toString().orEmpty() }))
                        }
                        function("error") { args ->
                            CairnLogger.e(TAG, LogSanitizer.sanitize(args.joinToString(" ") { it?.toString().orEmpty() }))
                        }
                    }

                    qjs.define("__cairnMeta") {
                        function("complete") { args ->
                            if (!resultDeferred.isCompleted) {
                                resultDeferred.complete(args.getOrNull(0)?.toString() ?: "null")
                            }
                        }
                        function("fail") { args ->
                            if (!resultDeferred.isCompleted) {
                                val msg = LogSanitizer.sanitize(args.getOrNull(0)?.toString() ?: "Metadata script error")
                                resultDeferred.completeExceptionally(IllegalStateException(msg))
                            }
                        }
                        asyncFunction("fetch") { args ->
                            if (closed.get()) return@asyncFunction encodeFetchError("Canceled")
                            val url = args.getOrNull(0)?.toString().orEmpty()
                            val optionsJson = args.getOrNull(1)?.toString()
                            performFetch(url, optionsJson, config.headers, activeCalls, closed)
                        }
                        function("hash") { args ->
                            PluginCryptoBridge.hashHex(
                                args.getOrNull(0)?.toString().orEmpty(),
                                args.getOrNull(1)?.toString().orEmpty()
                            )
                        }
                        function("aes") { args ->
                            PluginCryptoBridge.aesHex(
                                args.getOrNull(0) as? Boolean ?: (args.getOrNull(0)?.toString() == "true"),
                                args.getOrNull(1)?.toString().orEmpty(),
                                args.getOrNull(2)?.toString().orEmpty(),
                                args.getOrNull(3)?.toString().orEmpty(),
                                args.getOrNull(4)?.toString(),
                                args.getOrNull(5)?.toString().orEmpty()
                            )
                        }
                        function("rsaEncryptHex") { args ->
                            PluginCryptoBridge.rsaEncryptHex(
                                args.getOrNull(0)?.toString().orEmpty(),
                                args.getOrNull(1)?.toString().orEmpty(),
                                args.getOrNull(2)?.toString() ?: "NoPadding"
                            )
                        }
                        function("randomBytesHex") { args ->
                            PluginCryptoBridge.randomBytesHex((args.getOrNull(0) as? Number)?.toInt() ?: 16)
                        }
                        function("zlibInflateHex") { args ->
                            PluginCryptoBridge.zlibInflateHex(args.getOrNull(0)?.toString().orEmpty())
                        }
                        function("zlibDeflateHex") { args ->
                            PluginCryptoBridge.zlibDeflateHex(args.getOrNull(0)?.toString().orEmpty())
                        }
                    }
                }
            }

            val ctxMetaJson = MiniJson.encode(
                linkedMapOf<String, Any?>(
                    "name" to config.name,
                    "provider" to config.provider,
                    "baseUrl" to config.baseUrl,
                    "headers" to config.headers
                )
            )
            val argsArrayLiteral = if (argsJson.isEmpty()) "[]" else "[${argsJson.joinToString(",")}]"
            val wrapperJs = """
                (async function() {
                    const module = { exports: {} };
                    const exports = module.exports;
                    const __ctxMeta = $ctxMetaJson;
                    const ctx = {
                        name: __ctxMeta.name,
                        provider: __ctxMeta.provider,
                        baseUrl: __ctxMeta.baseUrl,
                        headers: __ctxMeta.headers,
                        async fetch(url, options) {
                            const raw = await __cairnMeta.fetch(String(url || ""), options ? JSON.stringify(options) : null);
                            return JSON.parse(raw);
                        },
                        crypto: {
                            hash: (algo, hex) => __cairnMeta.hash(String(algo), String(hex)),
                            aes: (encrypt, mode, padding, keyHex, ivHex, dataHex) =>
                                __cairnMeta.aes(Boolean(encrypt), String(mode), String(padding), String(keyHex), ivHex == null ? null : String(ivHex), String(dataHex)),
                            rsaEncryptHex: (dataHex, pubKey, padding) =>
                                __cairnMeta.rsaEncryptHex(String(dataHex), String(pubKey), padding == null ? "NoPadding" : String(padding)),
                            randomBytesHex: (size) => __cairnMeta.randomBytesHex(Number(size || 16)),
                            zlibInflateHex: (hex) => __cairnMeta.zlibInflateHex(String(hex)),
                            zlibDeflateHex: (hex) => __cairnMeta.zlibDeflateHex(String(hex))
                        }
                    };
                    try {
                        ${script}
                        const target = (module.exports && typeof module.exports[${MiniJson.quote(functionName)}] === "function")
                            ? module.exports[${MiniJson.quote(functionName)}]
                            : (globalThis.cairnMetadata && typeof globalThis.cairnMetadata[${MiniJson.quote(functionName)}] === "function")
                                ? globalThis.cairnMetadata[${MiniJson.quote(functionName)}]
                                : (typeof globalThis[${MiniJson.quote(functionName)}] === "function" ? globalThis[${MiniJson.quote(functionName)}] : null);
                        if (!target) {
                            __cairnMeta.complete("null");
                            return;
                        }
                        const args = $argsArrayLiteral;
                        args.push(ctx);
                        const value = await target.apply(null, args);
                        __cairnMeta.complete(value === undefined ? "null" : JSON.stringify(value));
                    } catch (e) {
                        __cairnMeta.fail(e && e.message ? String(e.message) : String(e));
                    }
                })();
            """.trimIndent()

            try {
                withTimeout(SCRIPT_TIMEOUT_MS) {
                    withContext(jsDispatcher) {
                        runtime.evaluate<Any?>(wrapperJs)
                    }
                    resultDeferred.await()
                }
            } catch (te: TimeoutCancellationException) {
                throw IOException("元数据脚本执行超时 (${SCRIPT_TIMEOUT_MS / 1000}s)", te)
            }
        } finally {
            closed.set(true)
            activeCalls.forEach { call -> runCatching { call.cancel() } }
            activeCalls.clear()
            withContext(NonCancellable + jsDispatcher) {
                runCatching { quickJs?.close() }
            }
            runCatching { jsDispatcher.close() }
            runCatching { jsExecutor.shutdown() }
        }
    }

    private suspend fun performFetch(
        url: String,
        optionsJson: String?,
        defaultHeaders: Map<String, String>,
        activeCalls: MutableSet<Call>,
        closed: AtomicBoolean
    ): String = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext encodeFetchError("Canceled")
        when (val check = NetworkUrlValidator.validateUrl(url)) {
            is NetworkUrlValidator.ValidationResult.Blocked -> return@withContext encodeFetchError(check.reason)
            is NetworkUrlValidator.ValidationResult.Allowed -> Unit
        }
        val options = optionsJson?.takeIf { it.isNotBlank() }?.let(MiniJson::parseObject)
        val method = options?.str("method")?.uppercase()?.takeIf { it in SUPPORTED_METHODS } ?: "GET"

        val mergedHeaders = LinkedHashMap<String, String>()
        mergedHeaders["User-Agent"] = DEFAULT_USER_AGENT
        defaultHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) mergedHeaders[k.trim()] = v
        }
        var explicitContentType: String? = null
        options?.obj("headers")?.map?.forEach { (k, v) ->
            val key = k.trim()
            val value = when (v) {
                is MiniJson.JsonStr -> v.value
                is MiniJson.JsonNum -> v.raw
                is MiniJson.JsonBool -> v.value.toString()
                else -> ""
            }
            if (key.isNotEmpty() && value.isNotEmpty()) {
                mergedHeaders[key] = value
                if (key.equals("Content-Type", ignoreCase = true)) {
                    explicitContentType = value
                }
            }
        }

        val reqBuilder = Request.Builder().url(url)
        mergedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        if (method in BODY_METHODS) {
            val bodyStr = options?.str("body").orEmpty()
            val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
            reqBuilder.method(method, bodyStr.toRequestBody(mediaType))
        } else {
            reqBuilder.method(method, null)
        }

        return@withContext try {
            if (closed.get()) return@withContext encodeFetchError("Canceled")
            val call = httpClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            if (closed.get()) {
                activeCalls.remove(call)
                call.cancel()
                return@withContext encodeFetchError("Canceled")
            }
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    activeCalls.remove(call)
                    call.cancel()
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        activeCalls.remove(call)
                        if (!cont.isActive) return
                        if (call.isCanceled()) {
                            cont.resume(encodeFetchError("Canceled"))
                        } else {
                            cont.resume(encodeFetchError(LogSanitizer.sanitize(e.message ?: "Request failed")))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        activeCalls.remove(call)
                        val encoded = try {
                            response.use { resp ->
                                val bodyText = NativeMetadataUtils.readCappedBody(resp, MAX_RESPONSE_BYTES)
                                val respHeaders = LinkedHashMap<String, String>()
                                resp.headers.names().forEach { name ->
                                    respHeaders[name.lowercase()] = resp.headers.values(name).joinToString("; ")
                                }
                                MiniJson.encode(
                                    linkedMapOf<String, Any?>(
                                        "ok" to resp.isSuccessful,
                                        "status" to resp.code,
                                        "headers" to respHeaders,
                                        "body" to bodyText
                                    )
                                )
                            }
                        } catch (t: Throwable) {
                            encodeFetchError(LogSanitizer.sanitize(t.message ?: "Request failed"))
                        }
                        if (cont.isActive) cont.resume(encoded)
                    }
                })
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            encodeFetchError(LogSanitizer.sanitize(t.message ?: "Request failed"))
        }
    }

    private fun encodeFetchError(message: String): String = MiniJson.encode(
        linkedMapOf<String, Any?>(
            "ok" to false,
            "status" to 0,
            "headers" to emptyMap<String, String>(),
            "body" to "",
            "error" to message
        )
    )

    companion object {
        private const val TAG = "MetadataScript"
        private const val DEFAULT_USER_AGENT = "CairnMusic/1.0"
        private const val SCRIPT_TIMEOUT_MS = 15_000L
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024L
        private val SUPPORTED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
        private val BODY_METHODS = setOf("POST", "PUT", "PATCH", "DELETE")
    }
}
