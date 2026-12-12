package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The models of OpenRouter the assistants can use: from `GET /v1/models?sort=most-popular` (OpenRouter's own order
 * of popularity), only models that read files (PDF) and images and call tools – the assistants work with tools and
 * the user's plans, sketches and screenshots. Kept for `modelsTtlMinutes`.
 */
@Service
class OpenRouterModels(private val client: OpenRouterClient, private val properties: AiProperties) {
    private val log = LoggerFactory.getLogger(OpenRouterModels::class.java)

    /** USD per million tokens (null: not given – e.g. no cache prices). */
    data class Prices(val input: Double, val output: Double, val cacheRead: Double?, val cacheWrite: Double?)

    data class Model(
        /** `company/model[:variant]`, e.g. `anthropic/claude-sonnet-5.5`, `qwen/qwen4-35b:free`. */
        val id: String,
        /** Without the company (`Claude Sonnet 5.5`). */
        val name: String,
        /** The model's company (`Anthropic`). */
        val owner: String,
        val prices: Prices,
        val contextLength: Int?,
        val maxOutput: Int?,
        /** Place in OpenRouter's popularity order (1 = the most popular) among the models listed here. */
        val rank: Int,
        /** A free variant (rate-limited by OpenRouter). */
        val free: Boolean,
        /** One of the recommended families (Claude Sonnet / Opus, GPT Sol / Astra, Gemini Neon / Carbon), the newest of it. */
        val recommended: Boolean,
        /** Read by OpenRouter's Anthropic Messages format (`/v1/messages`) – a Claude model; others by Chat Completions. */
        val anthropic: Boolean,
        /** The day the model is withdrawn, or null. */
        val expirationDate: String?,
        val description: String,
    )

    data class Catalog(val models: List<Model>, val fetchedAt: Instant)

    @Volatile private var cached: Catalog? = null
    private val lock = Any()

    /** The list (from the cache while fresh; `refresh` – fetched again). */
    fun catalog(refresh: Boolean = false): Catalog {
        val c = cached
        if (!refresh && c != null && c.fetchedAt.plusSeconds(properties.openrouter.modelsTtlMinutes * 60).isAfter(Instant.now())) return c
        synchronized(lock) {
            val again = cached
            if (!refresh && again != null && again !== c) return again
            val tree = runCatching { client.models(QUERY) }.getOrElse { e ->
                // a filter the API does not take (it should) – the plain popular list, filtered here
                log.warn("Lista modeli OpenRouter z filtrami się nie udała ({}) – pobieram bez filtrów", e.message)
                client.models("?sort=most-popular")
            }
            val fresh = Catalog(parse(tree), Instant.now())
            cached = fresh
            return fresh
        }
    }

    /** When the list could not be fetched for a chat – not tried again for a while (no delay in every request). */
    @Volatile private var failedAt: Instant? = null

    /** The cached list, else fetched (not again soon after a failure) – for prices and limits of a model in a chat. */
    fun cachedOrFetch(): Catalog? {
        cached?.let { return it }
        failedAt?.let { if (it.plusSeconds(RETRY_AFTER_FAILURE_S).isAfter(Instant.now())) return null }
        return runCatching { catalog() }.onFailure {
            failedAt = Instant.now()
            log.info("Brak listy modeli OpenRouter: {}", it.message)
        }.getOrNull()
    }

    fun find(id: String): Model? = cachedOrFetch()?.models?.firstOrNull { it.id == id }

    /** The screening model: the configured one, else the newest Claude Haiku on the list. */
    fun screeningModel(): String {
        val wanted = properties.openrouter.screeningModel
        val models = cachedOrFetch()?.models ?: return wanted
        if (models.any { it.id == wanted }) return wanted
        return models.filter { HAIKU.matches(it.id) }.maxByOrNull { versionKey(it.id) }?.id ?: wanted
    }

    companion object {
        const val QUERY = "?sort=most-popular&input_modalities=file,image&supported_parameters=tools"
        const val RETRY_AFTER_FAILURE_S = 300L
        private val HAIKU = Regex("^anthropic/claude-haiku-[0-9.]+$")

        /** The recommended families: the newest model of each is marked. */
        val RECOMMENDED = listOf(
            Regex("^anthropic/claude-sonnet-[0-9.]+$"),
            Regex("^anthropic/claude-opus-[0-9.]+$"),
            Regex("^openai/gpt-[0-9.]+-sol$"),
            Regex("^openai/gpt-[0-9.]+-astra$"),
            Regex("^google/gemini-[0-9.]+-neon$"),
            Regex("^google/gemini-[0-9.]+-carbon$"),
        )

        /**
         * The models from the API's answer, in its order: reading files and images, calling tools, writing text; not
         * the Batch variants (not for a chat), not the aliases (`…-latest` – the same model again) and not the routers
         * (prices −1 – the model is chosen per request).
         */
        fun parse(tree: JsonNode): List<Model> {
            val raw = tree.path("data").toList().filter { m ->
                val id = m.path("id").asText("")
                val arch = m.path("architecture")
                val inputs = arch.path("input_modalities").map { it.asText() }.toSet()
                val outputs = arch.path("output_modalities").map { it.asText() }.toSet()
                val params = m.path("supported_parameters").map { it.asText() }.toSet()
                val p = m.path("pricing")
                AiSettingsService.OPENROUTER_MODEL_ID.matches(id) &&
                    "file" in inputs && "image" in inputs && (outputs.isEmpty() || "text" in outputs) && "tools" in params &&
                    variant(id) != "batch" && !base(id).endsWith("-latest") &&
                    (p.path("prompt").asText("0").toDoubleOrNull() ?: -1.0) >= 0 && (p.path("completion").asText("0").toDoubleOrNull() ?: -1.0) >= 0
            }
            // the newest model of each recommended family (by its creation date)
            val recommended = RECOMMENDED.mapNotNull { family ->
                raw.filter { family.matches(it.path("id").asText()) }.maxByOrNull { it.path("created").asLong(0) }?.path("id")?.asText()
            }.toSet()
            return raw.mapIndexed { i, m ->
                val id = m.path("id").asText()
                val fullName = m.path("name").asText(id)
                val colon = fullName.indexOf(": ")
                val p = m.path("pricing")
                fun perMillion(key: String): Double? = p.path(key).asText("").toDoubleOrNull()?.let { Math.round(it * 1_000_000 * 10_000) / 10_000.0 }
                val prices = Prices(perMillion("prompt") ?: 0.0, perMillion("completion") ?: 0.0, perMillion("input_cache_read"), perMillion("input_cache_write"))
                val expiration = m.path("expiration_date").asText("").takeIf { it.isNotBlank() && it != "null" }
                Model(
                    id = id,
                    name = if (colon > 0) fullName.substring(colon + 2) else fullName,
                    owner = if (colon > 0) fullName.substring(0, colon) else id.substringBefore('/').replaceFirstChar { it.uppercase() },
                    prices = prices,
                    contextLength = m.path("context_length").asInt(0).takeIf { it > 0 } ?: m.path("top_provider").path("context_length").asInt(0).takeIf { it > 0 },
                    maxOutput = m.path("top_provider").path("max_completion_tokens").asInt(0).takeIf { it > 0 },
                    rank = i + 1,
                    free = variant(id) == "free" || (prices.input == 0.0 && prices.output == 0.0),
                    recommended = id in recommended,
                    anthropic = id.startsWith("anthropic/"),
                    expirationDate = expiration?.take(10),
                    description = m.path("description").asText("").take(400),
                )
            }
        }

        private fun base(id: String) = id.substringBefore(':')
        private fun variant(id: String) = if (':' in id) id.substringAfter(':') else null

        /** `anthropic/claude-haiku-5.5` → [5, 5] for comparing versions. */
        private fun versionKey(id: String): Long = Regex("[0-9]+").findAll(id.substringAfterLast('-')).map { it.value.toLong() }.fold(0L) { acc, n -> acc * 1000 + n }
    }
}
