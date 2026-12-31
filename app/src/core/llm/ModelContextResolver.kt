package io.manoe.agent.core.llm

import io.manoe.agent.core.json.JObj
import io.manoe.agent.core.json.JsonCodec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

internal object ModelContextResolver {
    const val DEFAULT_FALLBACK_WINDOW = 128_000
    const val MIN_WINDOW = 4_096
    const val MAX_WINDOW = 10_000_000

    private const val CACHE_TTL_MS = 10 * 60_000L
    private data class CacheEntry(val window: Int?, val fetchedAtMs: Long)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val SHORTHAND_RE = Regex("^(\\d+(?:\\.\\d+)?)\\s*([kKmM])?$")
    private val ERROR_LIMIT_PATTERNS = listOf(
        Regex("maximum context length is\\s+(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("context[_\\s-]*length[^\\d]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("max(?:imum)?[_\\s-]*(?:input[_\\s-]*)?tokens[^\\d]{0,20}(\\d{4,8})", RegexOption.IGNORE_CASE),
        Regex("limit of\\s+(\\d{4,8})\\s*tokens", RegexOption.IGNORE_CASE)
    )

    fun parseWindowInput(raw: String): Int {
        val clean = raw.trim().replace(",", "").replace("_", "")
        if (clean.isEmpty() || clean == "0") return 0
        val m = SHORTHAND_RE.matchEntire(clean) ?: return 0
        val base = m.groupValues[1].toDoubleOrNull() ?: return 0
        val unit = m.groupValues[2].lowercase()
        val value = when (unit) {
            "m" -> (base * 1_000_000.0).toLong()
            "k" -> (base * 1_000.0).toLong()
            else -> base.toLong()
        }
        return if (value <= 0L) 0 else value.coerceIn(MIN_WINDOW.toLong(), MAX_WINDOW.toLong()).toInt()
    }

    fun formatTokens(tokens: Int): String = when {
        tokens <= 0 -> "自动上下文"
        tokens >= 1_000_000 && tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}M"
        tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
        tokens >= 1_000 -> "${tokens / 1_000}K"
        else -> "$tokens"
    }

    fun guessByModelName(model: String): Int? {
        val m = model.trim().lowercase()
        if (m.isEmpty()) return null
        return when {
            m.contains("gemini-3") || m.contains("gemini-2") || m.contains("gemini-1.5") ||
                m.contains("gpt-4.1") || m.contains("gpt-5") ||
                m.contains("qwen-long") || m.contains("qwen3") ||
                m.contains("llama-4") || m.contains("maverick") || m.contains("scout") -> 1_000_000
            m.contains("claude-4") || m.contains("claude-3") ||
                m.contains("claude-sonnet") || m.contains("claude-opus") || m.contains("claude-haiku") ||
                m.contains("grok-4") ||
                m.startsWith("o1") || m.contains("/o1") ||
                m.startsWith("o3") || m.contains("/o3") ||
                m.startsWith("o4") || m.contains("/o4") -> 200_000
            m.contains("deepseek") || m.contains("gpt-4o") || m.contains("gpt-4-turbo") ||
                m.contains("qwen") || m.contains("glm-4") || m.contains("kimi") ||
                m.contains("moonshot") || m.contains("doubao") || m.contains("grok") ||
                m.contains("mistral") || m.contains("llama-3") -> 128_000
            else -> null
        }
    }

    fun extractLimitFromError(detail: String): Int? {
        for (re in ERROR_LIMIT_PATTERNS) {
            val hit = re.find(detail)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (hit != null && hit in MIN_WINDOW..MAX_WINDOW) return hit
        }
        return null
    }

    fun extractWindowFromModelObj(obj: JObj): Int? {
        val directKeys = listOf(
            "context_length", "max_model_len", "max_context_length",
            "context_window", "input_token_limit", "max_input_tokens", "n_ctx"
        )
        for (k in directKeys) {
            val v = obj.intOrNull(k)
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        obj.objOrNull("top_provider")?.let { tp ->
            val v = tp.intOrNull("context_length")
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        obj.objOrNull("limits")?.let { lim ->
            val v = lim.intOrNull("context_length") ?: lim.intOrNull("input_tokens")
            if (v != null && v in MIN_WINDOW..MAX_WINDOW) return v
        }
        return null
    }

    fun resolveFastAndProbeAsync(config: LlmConfig, onUpdated: (Int) -> Unit): Pair<Int, String> {
        if (config.contextWindow > 0) {
            return config.contextWindow.coerceIn(MIN_WINDOW, MAX_WINDOW) to "user"
        }
        val model = config.model.trim()
        val cacheKey = "${config.modelsEndpoint()}|$model"
        val now = System.currentTimeMillis()
        val cached = cache[cacheKey]
        if (cached != null && now - cached.fetchedAtMs in 0L..CACHE_TTL_MS) {
            cached.window?.let { return it to "api" }
            val guessed = guessByModelName(model)
            return if (guessed != null) guessed to "model" else DEFAULT_FALLBACK_WINDOW to "default"
        }
        if (config.baseUrl.isNotBlank() && model.isNotEmpty()) {
            Thread({
                val probed = probeModelsEndpoint(config)
                cache[cacheKey] = CacheEntry(probed, System.currentTimeMillis())
                if (probed != null) onUpdated(probed)
            }, "manoe-model-probe").apply { isDaemon = true }.start()
        }
        val guessed = guessByModelName(model)
        return if (guessed != null) guessed to "model" else DEFAULT_FALLBACK_WINDOW to "default"
    }

    data class RemoteModelInfo(val id: String, val contextWindow: Int?)

    fun fetchModels(config: LlmConfig): Result<List<RemoteModelInfo>> {
        val endpoint = config.modelsEndpoint()
            ?: return Result.failure(IllegalArgumentException("请先填写 API 地址"))
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/json")
                val key = config.apiKey.trim()
                if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val raw = stream.use { s ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > 2_000_000) break
                    }
                    out.toString("UTF-8")
                }
                if (code !in 200..299) {
                    val err = runCatching { JsonCodec.parseObject(raw).objOrNull("error")?.strOrNull("message") }.getOrNull()
                        ?: raw.take(180)
                    throw IOException("HTTP $code: $err")
                }
                val root = JsonCodec.parseObject(raw)
                val data = root.arrOrNull("data") ?: root.arrOrNull("models")
                val out = ArrayList<RemoteModelInfo>()
                if (data != null) {
                    for (i in 0 until data.size) {
                        val item = data[i] as? JObj ?: continue
                        val id = item.strOrNull("id") ?: item.strOrNull("name") ?: continue
                        val win = extractWindowFromModelObj(item)
                        out.add(RemoteModelInfo(id, win))
                        if (win != null) {
                            cache["$endpoint|$id"] = CacheEntry(win, System.currentTimeMillis())
                        }
                    }
                } else {
                    val id = root.strOrNull("id") ?: config.model.trim()
                    if (id.isNotEmpty()) {
                        val win = extractWindowFromModelObj(root)
                        out.add(RemoteModelInfo(id, win))
                    }
                }
                out.sortedBy { it.id.lowercase() }
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }

    internal fun clearCache() = cache.clear()

    private fun probeModelsEndpoint(config: LlmConfig): Int? {
        val endpoint = config.modelsEndpoint() ?: return null
        val targetModel = config.model.trim()
        return runCatching {
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2_500
                readTimeout = 3_000
                setRequestProperty("Accept", "application/json")
                val key = config.apiKey.trim()
                if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.use { s ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > 2_000_000) break
                    }
                    out.toString("UTF-8")
                }
                val root = JsonCodec.parseObject(raw)
                // Case 1: /models/{id} single object
                extractWindowFromModelObj(root)?.let { return@runCatching it }
                // Case 2: OpenAI / OpenRouter / vLLM {"data": [...]}
                val data = root.arrOrNull("data") ?: root.arrOrNull("models") ?: return@runCatching null
                var suffixMatch: Int? = null
                for (i in 0 until data.size) {
                    val item = data[i] as? JObj ?: continue
                    val id = item.strOrNull("id") ?: item.strOrNull("name") ?: continue
                    val win = extractWindowFromModelObj(item) ?: continue
                    if (id.equals(targetModel, ignoreCase = true)) return@runCatching win
                    if (suffixMatch == null && (id.endsWith("/$targetModel", ignoreCase = true) ||
                            targetModel.endsWith("/$id", ignoreCase = true))
                    ) {
                        suffixMatch = win
                    }
                }
                suffixMatch
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()
    }
}
