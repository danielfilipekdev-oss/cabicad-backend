package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The image models of OpenRouter's Image API for the visualisations: `GET /v1/images/models` (what each takes – the
 * number of reference images, aspect ratios, resolutions…), only the models that take reference images (the
 * screenshot of the scene is the first one) and write raster images; the order of popularity from
 * `GET /v1/models?output_modalities=image&sort=most-popular`; the prices from each model's endpoints
 * (`GET /v1/images/models/{id}/endpoints` – per image, per megapixel or per tokens, as the provider bills). Kept
 * for `modelsTtlMinutes`.
 */
@Service
class OpenRouterImageModels(
    private val client: OpenRouterClient,
    private val settings: AiSettingsService,
    private val properties: AiProperties,
) {
    private val log = LoggerFactory.getLogger(OpenRouterImageModels::class.java)

    /** One billable line of an endpoint: e.g. `output_image` 0.067 USD per `image`. */
    data class Price(val billable: String, val costUsd: Double, val unit: String)

    data class ImageModel(
        /** `company/model`, e.g. `google/gemini-3.1-flash-image`. */
        val id: String,
        /** Without the company (`Gemini 3.1 Flash Image`). */
        val name: String,
        val owner: String,
        val description: String,
        val created: Long,
        /** Place in OpenRouter's popularity order among the models listed here (1 = the most popular). */
        val rank: Int,
        /** One of the models recommended for the visualisations. */
        val recommended: Boolean,
        /** How many reference images it takes (the screenshot, the user's images, the decor samples). */
        val maxReferences: Int,
        /** Empty = not said (the request leaves the parameter out). */
        val aspectRatios: List<String>,
        val resolutions: List<String>,
        val outputFormats: List<String>,
        val seed: Boolean,
        /** The prices of its first endpoint (empty – not known). */
        val prices: List<Price>,
    )

    data class Catalog(val models: List<ImageModel>, val fetchedAt: Instant)

    @Volatile private var cached: Catalog? = null
    @Volatile private var failedAt: Instant? = null
    private val lock = Any()

    /** The list (from the cache while fresh; `refresh` – fetched again). */
    fun catalog(refresh: Boolean = false): Catalog {
        val c = cached
        if (!refresh && c != null && c.fetchedAt.plusSeconds(properties.openrouter.modelsTtlMinutes * 60).isAfter(Instant.now())) return c
        synchronized(lock) {
            val again = cached
            if (!refresh && again != null && again !== c) return again
            val key = runCatching { settings.openRouterKey() }.getOrNull()
            val tree = client.imageModels(key)
            val popular = runCatching { client.models("?output_modalities=image&sort=most-popular").path("data").map { it.path("id").asText() } }
                .onFailure { log.info("Kolejność popularności modeli obrazu niedostępna: {}", it.message) }
                .getOrDefault(emptyList())
            val models = parse(tree, popular, emptyMap())
            val prices = fetchPrices(key, models.map { it.id })
            val fresh = Catalog(models.map { it.copy(prices = prices[it.id] ?: emptyList()) }, Instant.now())
            cached = fresh
            return fresh
        }
    }

    /** A model of the list (the cached one, else fetched – not again soon after a failure); null – not known. */
    fun find(id: String): ImageModel? {
        val c = cached ?: run {
            failedAt?.let { if (it.plusSeconds(OpenRouterModels.RETRY_AFTER_FAILURE_S).isAfter(Instant.now())) return null }
            runCatching { catalog() }.onFailure {
                failedAt = Instant.now()
                log.info("Brak listy modeli obrazu OpenRouter: {}", it.message)
            }.getOrNull()
        }
        return c?.models?.firstOrNull { it.id == id }
    }

    /** The prices of every model, a few at a time (a failed one – no price). */
    private fun fetchPrices(key: String?, ids: List<String>): Map<String, List<Price>> {
        if (ids.isEmpty()) return emptyMap()
        val pool = Executors.newFixedThreadPool(minOf(6, ids.size))
        try {
            val futures = ids.associateWith { id -> pool.submit(Callable { parsePrices(client.imageModelEndpoints(key, id)) }) }
            return futures.mapValues { (id, f) ->
                runCatching { f.get(30, TimeUnit.SECONDS) }.onFailure { log.debug("Brak cen modelu {}: {}", id, it.message) }.getOrDefault(emptyList())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        /** The models recommended for the visualisations (realistic, several reference images). */
        val RECOMMENDED = setOf(
            "openai/gpt-image-2",
            "google/gemini-3-pro-image",
            "google/gemini-3.1-flash-image",
            "bytedance-seed/seedream-5-0-pro",
            "black-forest-labs/flux.2-pro",
            "black-forest-labs/flux.2-flex",
        )

        /** What the visualisations can ask for: raster images. */
        val RASTER_FORMATS = setOf("png", "jpeg", "jpg", "webp")

        /** Values of a parameter descriptor: an enum (`values`) or a plain array; empty – not said. */
        private fun values(d: JsonNode): List<String> = when {
            d.isArray -> d.map { it.asText() }
            d.path("values").isArray -> d.path("values").map { it.asText() }
            d.path("enum").isArray -> d.path("enum").map { it.asText() }
            else -> emptyList()
        }

        /**
         * The models of `GET /v1/images/models`: writing images, taking at least one reference image, raster output;
         * in the order of `popular` (the rest after them, the newest first).
         */
        fun parse(tree: JsonNode, popular: List<String>, prices: Map<String, List<Price>>): List<ImageModel> {
            val order = popular.withIndex().associate { (i, id) -> id to i }
            val raw = tree.path("data").toList().mapNotNull { m ->
                val id = m.path("id").asText("")
                if (!AiSettingsService.OPENROUTER_MODEL_ID.matches(id)) return@mapNotNull null
                val arch = m.path("architecture")
                val inputs = arch.path("input_modalities").map { it.asText() }.toSet()
                val outputs = arch.path("output_modalities").map { it.asText() }.toSet()
                if (outputs.isNotEmpty() && "image" !in outputs) return@mapNotNull null
                val params = m.path("supported_parameters")
                val refs = params.path("input_references")
                val maxRefs = when {
                    refs.isObject && refs.has("max") -> refs.path("max").asInt(0)
                    "image" in inputs -> 1
                    else -> 0
                }
                if (maxRefs < 1) return@mapNotNull null
                val formats = values(params.path("output_format"))
                if (formats.isNotEmpty() && formats.none { it.lowercase() in RASTER_FORMATS }) return@mapNotNull null
                val fullName = m.path("name").asText(id)
                val colon = fullName.indexOf(": ")
                ImageModel(
                    id = id,
                    name = if (colon > 0) fullName.substring(colon + 2) else fullName,
                    owner = if (colon > 0) fullName.substring(0, colon) else id.substringBefore('/').replaceFirstChar { it.uppercase() },
                    description = m.path("description").asText("").take(400),
                    created = m.path("created").asLong(0),
                    rank = 0,
                    recommended = id in RECOMMENDED,
                    maxReferences = maxRefs,
                    aspectRatios = values(params.path("aspect_ratio")),
                    resolutions = values(params.path("resolution")),
                    outputFormats = formats,
                    seed = params.has("seed"),
                    prices = prices[id] ?: emptyList(),
                )
            }
            return raw
                .sortedWith(compareBy<ImageModel> { order[it.id] ?: Int.MAX_VALUE }.thenByDescending { it.created })
                .mapIndexed { i, m -> m.copy(rank = i + 1) }
        }

        /** The pricing lines of the first endpoint of `GET /v1/images/models/{id}/endpoints`. */
        fun parsePrices(tree: JsonNode): List<Price> {
            val endpoint = tree.path("endpoints").firstOrNull() ?: tree.path("data").path("endpoints").firstOrNull() ?: return emptyList()
            return endpoint.path("pricing").mapNotNull { p ->
                val cost = p.path("cost_usd").takeIf { it.isNumber || it.isTextual }?.asText()?.toDoubleOrNull() ?: return@mapNotNull null
                Price(p.path("billable").asText(""), cost, p.path("unit").asText(""))
            }
        }
    }
}
