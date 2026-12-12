package pl.cabicad.backend.models

import com.fasterxml.jackson.databind.JsonNode
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant

/**
 * What a model of fal can take – read from its OpenAPI schema (the names of the fields of its input): a description
 * (`prompt`), photos (one `image_url` / a list `image_urls` / views `back_image_url`…), a description of the texture
 * only (`texture_prompt`), a limit of the triangles, PBR, the size (`bbox_condition`)… The models differ, so the
 * request (`ModelOrder`) is mapped onto the fields a model has (`input`); a field it does not have is left out.
 */
data class FalCapabilities(
    val prompt: String? = null,
    val negativePrompt: String? = null,
    val texturePrompt: String? = null,
    /** The field of one photo (the front). */
    val imageField: String? = null,
    /** The field of a list of photos. */
    val imagesField: String? = null,
    val maxImages: Int = 0,
    /** Fields of the other views: back / left / right. */
    val views: Map<String, String> = emptyMap(),
    val faceField: String? = null,
    val faceMin: Int? = null,
    val faceMax: Int? = null,
    val textureField: String? = null,
    val pbrField: String? = null,
    /** `material` with "PBR" among its values (Rodin). */
    val materialField: String? = null,
    val textureQualityField: String? = null,
    val textureQualityValues: List<String> = emptyList(),
    val geometryQualityField: String? = null,
    val geometryQualityValues: List<String> = emptyList(),
    /** `quality_mesh_option` – "20K Triangle"… (Rodin). */
    val meshOptionField: String? = null,
    val meshOptions: List<String> = emptyList(),
    val bboxField: String? = null,
    val seedField: String? = null,
) {
    val text: Boolean get() = prompt != null
    val images: Int get() = if (imagesField != null) maxOf(maxImages, 1) else if (imageField != null) 1 + views.size else 0
    /** "yes" – a description with the photos; "texture" – a description of the texture only; "no" – the photos alone. */
    val textWithImages: String get() = when {
        images == 0 -> "no"
        prompt != null -> "yes"
        texturePrompt != null -> "texture"
        else -> "no"
    }
}

/** A generation asked for, whatever the model: mapped onto its fields by `FalCatalog.input`. */
data class ModelOrder(
    val prompt: String? = null,
    val negativePrompt: String? = null,
    val texturePrompt: String? = null,
    /** URLs on fal's CDN, the front first, with their views. */
    val images: List<Pair<String, String>> = emptyList(),
    val faceLimit: Int? = null,
    val quality: String = "standard",
    /** Real size [mm] – width, height, depth. */
    val size: List<Double>? = null,
    val seed: Int? = null,
)

data class FalModel(
    val endpointId: String,
    val name: String,
    val owner: String,
    val description: String,
    val category: String,
    val rank: Int,
    val thumbnail: String?,
    val recommended: Boolean,
    val deprecated: Boolean,
    val capabilities: FalCapabilities,
    val unitPrice: Double?,
    val unit: String?,
    /** USD of one model at the standard quality (the known prices of the recommended ones, else the price per generation). */
    val estimate: Double?,
)

@Service
class FalCatalog(private val client: FalClient, private val settings: FalSettingsService) {
    companion object {
        val CATEGORIES = mapOf("text" to "text-to-3d", "image" to "image-to-3d")
        /** ★ – the models the plan recommends (2026-12): Tripo H3.1, Rodin v2, Hunyuan 3D v3.1 Rapid, Meshy 7.1. */
        val RECOMMENDED = setOf(
            "tripo3d/h3.1/text-to-3d", "tripo3d/h3.1/image-to-3d", "tripo3d/h3.5/text-to-3d", "tripo3d/h3.5/image-to-3d",
            "fal-ai/hyper3d/rodin/v2.5", "fal-ai/hyper3d/rodin/v2.5/text-to-3d", "fal-ai/hyper3d/rodin/v2",
            "fal-ai/hunyuan-3d/v3.1/pro/text-to-3d", "fal-ai/hunyuan-3d/v3.1/pro/image-to-3d",
            "meshy/v7.5/text-to-3d", "meshy/v7.5/image-to-3d",
        )
        private val PER_GENERATION = setOf("generation", "generations", "request", "requests", "model", "models", "unit", "units", "3d model", "3d models", "call", "calls")

        /**
         * USD of one model as CabiCAD orders it (always textured; "fast" – no PBR maps, "detailed" – the better texture and
         * geometry where the model has them; no paid add-ons): the prices on fal's pages of these models (2026-12-10).
         * `images` – photos sent (some models bill the other views).
         */
        fun knownPrice(endpointId: String, quality: String, images: Int = 1): Double? {
            val detailed = quality == "detailed"
            val pbr = if (quality == "fast") 0.0 else 0.15
            return when (endpointId) {
                "tripo3d/h3.1/image-to-3d" -> if (detailed) 0.40 + 0.20 else 0.30
                "tripo3d/h3.1/text-to-3d" -> if (detailed) 0.30 + 0.20 else 0.20
                "tripo3d/h3.5/image-to-3d", "tripo3d/h3.5/text-to-3d", "tripo3d/h3.5/multiview-to-3d" -> if (detailed) 0.50 + 0.15 else 0.40
                "fal-ai/hyper3d/rodin/v2", "fal-ai/hyper3d/rodin/v2.5", "fal-ai/hyper3d/rodin/v2.5/text-to-3d" -> 0.40
                "fal-ai/hyper3d/rodin/v2.5/fast", "fal-ai/hyper3d/rodin/v2.5/text-to-3d/fast" -> 0.10
                "fal-ai/hunyuan-3d/v3.1/pro/image-to-3d", "fal-ai/hunyuan-3d/v3.1/pro/text-to-3d" -> 0.375 + pbr + if (images > 1) 0.15 else 0.0
                "fal-ai/hunyuan-3d/v3.1/rapid/image-to-3d", "fal-ai/hunyuan-3d/v3.1/rapid/text-to-3d" -> 0.225 + pbr
                "meshy/v7.5/image-to-3d", "meshy/v7.5/text-to-3d", "meshy/v7.5/multi-image-to-3d",
                "meshy/v7.1/image-to-3d", "meshy/v7.1/text-to-3d", "meshy/v7.1/multi-image-to-3d" -> 1.20
                else -> null
            }
        }

        /** The model gives a 3D model file (not only motion, depth maps…): its result has a mesh / GLB field. */
        fun givesModel(openapi: JsonNode): Boolean {
            val schemas = openapi.path("components").path("schemas")
            val outputs = schemas.fields().asSequence().filter { it.key.endsWith("Output") }.toList()
            if (outputs.isEmpty()) return true
            val names = setOf("model_glb", "model_mesh", "model_urls", "glb", "model", "mesh", "model_file")
            return outputs.any { (_, s) -> s.path("properties").fieldNames().asSequence().any { it in names } }
        }

        private fun prop(props: JsonNode, vararg names: String): String? = names.firstOrNull { props.has(it) }

        /** The fields of the input from an endpoint's OpenAPI schema. */
        fun capabilities(openapi: JsonNode): FalCapabilities {
            val schemas = openapi.path("components").path("schemas")
            fun resolve(n: JsonNode): JsonNode {
                val ref = n.path("\$ref").asText("")
                return if (ref.startsWith("#/components/schemas/")) schemas.path(ref.removePrefix("#/components/schemas/")) else n
            }
            // the request body of the POST of the queue; else the first schema named …Input
            val body = openapi.path("paths").fields().asSequence().mapNotNull { (_, p) ->
                p.path("post").path("requestBody").path("content").path("application/json").path("schema").takeIf { !it.isMissingNode }
            }.firstOrNull()?.let(::resolve)
                ?: schemas.fields().asSequence().firstOrNull { it.key.endsWith("Input") }?.value
                ?: return FalCapabilities()
            val props = body.path("properties")
            fun p(name: String?) = name?.let { resolve(props.path(it)) }
            fun enumOf(name: String?): List<String> {
                val n = p(name) ?: return emptyList()
                val direct = n.path("enum").map { it.asText() }
                return direct.ifEmpty { n.path("anyOf").flatMap { a -> resolve(a).path("enum").map { it.asText() } } }
            }
            val imagesField = prop(props, "image_urls", "input_image_urls", "images")?.takeIf { p(it)!!.path("type").asText() == "array" || p(it)!!.has("items") }
            val faceField = prop(props, "face_limit", "target_face_num", "target_polycount", "face_count", "num_faces", "target_face_count")
            val views = listOf("back", "left", "right").mapNotNull { v -> prop(props, "${v}_image_url", "${v}_view_url")?.let { v to it } }.toMap()
            val material = prop(props, "material")?.takeIf { enumOf(it).any { e -> e.equals("PBR", true) } }
            return FalCapabilities(
                prompt = prop(props, "prompt", "text_prompt"),
                negativePrompt = prop(props, "negative_prompt"),
                texturePrompt = prop(props, "texture_prompt"),
                imageField = prop(props, "image_url", "input_image_url", "front_image_url"),
                imagesField = imagesField,
                maxImages = imagesField?.let { p(it)!!.path("maxItems").asInt(4) } ?: 0,
                views = views,
                faceField = faceField,
                faceMin = faceField?.let { p(it)!!.path("minimum").takeIf { m -> m.isNumber }?.asInt() },
                faceMax = faceField?.let { p(it)!!.path("maximum").takeIf { m -> m.isNumber }?.asInt() },
                textureField = prop(props, "texture", "should_texture", "enable_texture", "generate_texture", "texture_enabled"),
                pbrField = prop(props, "pbr", "enable_pbr"),
                materialField = material,
                textureQualityField = prop(props, "texture_quality"),
                textureQualityValues = enumOf(prop(props, "texture_quality")),
                geometryQualityField = prop(props, "geometry_quality"),
                geometryQualityValues = enumOf(prop(props, "geometry_quality")),
                meshOptionField = prop(props, "quality_mesh_option"),
                meshOptions = enumOf(prop(props, "quality_mesh_option")),
                bboxField = prop(props, "bbox_condition"),
                seedField = prop(props, "model_seed", "seed"),
            )
        }

        /** The input of a model for an order: only the fields it has. */
        fun input(c: FalCapabilities, o: ModelOrder): Map<String, Any?> {
            val m = linkedMapOf<String, Any?>()
            o.prompt?.takeIf { it.isNotBlank() && c.prompt != null && (o.images.isEmpty() || c.textWithImages == "yes") }?.let { m[c.prompt!!] = it.take(1000) }
            o.negativePrompt?.takeIf { it.isNotBlank() && c.negativePrompt != null }?.let { m[c.negativePrompt!!] = it.take(250) }
            o.texturePrompt?.takeIf { it.isNotBlank() && c.texturePrompt != null }?.let { m[c.texturePrompt!!] = it.take(600) }
            if (o.images.isNotEmpty()) {
                val front = o.images.firstOrNull { it.second == "front" } ?: o.images.first()
                if (c.imagesField != null) m[c.imagesField] = (listOf(front) + o.images.filter { it !== front }).take(maxOf(c.maxImages, 1)).map { it.first }
                else if (c.imageField != null) {
                    m[c.imageField] = front.first
                    for ((view, field) in c.views) o.images.firstOrNull { it.second == view }?.let { m[field] = it.first }
                }
            }
            o.faceLimit?.let { f ->
                // a minimum above the budget (Hunyuan: 40 000, billed extra) – left to the model; simplified here anyway
                if (c.faceField != null && (c.faceMin ?: 0) <= f) m[c.faceField] = f.coerceIn(c.faceMin ?: 1, c.faceMax ?: Int.MAX_VALUE)
                if (c.meshOptionField != null && c.meshOptions.isNotEmpty()) {
                    // the triangle option nearest above the limit ("20K Triangle" for 15 000)
                    val tri = c.meshOptions.mapNotNull { s -> Regex("""(\d+)\s*K\s*Triangle""", RegexOption.IGNORE_CASE).find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { s to it * 1000 } }
                    (tri.filter { it.second >= f }.minByOrNull { it.second } ?: tri.maxByOrNull { it.second })?.let { m[c.meshOptionField] = it.first }
                }
            }
            // always textured (a grey model is no use in a room); "fast" – no PBR maps
            c.textureField?.let { m[it] = true }
            c.pbrField?.let { m[it] = o.quality != "fast" }
            c.materialField?.let { m[it] = if (o.quality == "fast") "Shaded" else "PBR" }
            c.textureQualityField?.let { f -> listOf(if (o.quality == "detailed") "detailed" else "standard").firstOrNull { it in c.textureQualityValues || c.textureQualityValues.isEmpty() }?.let { m[f] = it } }
            c.geometryQualityField?.let { f -> listOf(if (o.quality == "detailed") "detailed" else "standard").firstOrNull { it in c.geometryQualityValues || c.geometryQualityValues.isEmpty() }?.let { m[f] = it } }
            if (c.bboxField != null && o.size != null && o.size.size == 3) m[c.bboxField] = o.size.map { it.toInt().coerceAtLeast(1) }
            if (c.seedField != null && o.seed != null) m[c.seedField] = o.seed
            return m
        }

        /** The URL of the GLB in a model's result (`model_mesh.url`, `model_glb.url`, `model_urls.glb`… – searched). */
        fun glbUrl(result: JsonNode): String? {
            val preferred = listOf("model_glb", "model_mesh", "glb", "model", "mesh", "model_file", "output")
            for (k in preferred) {
                val n = result.path(k)
                if (n.isObject && n.path("url").isTextual && looksGlb(n)) return n.path("url").asText()
                if (n.isTextual && n.asText().lowercase().substringBefore('?').endsWith(".glb")) return n.asText()
            }
            result.path("model_urls").path("glb").let { if (it.isTextual) return it.asText(); if (it.path("url").isTextual) return it.path("url").asText() }
            var found: String? = null
            fun walk(n: JsonNode) {
                if (found != null) return
                if (n.isObject) {
                    if (n.path("url").isTextual && looksGlb(n) && n.path("url").asText().lowercase().substringBefore('?').endsWith(".glb")) { found = n.path("url").asText(); return }
                    if (n.path("url").isTextual && n.path("content_type").asText() == "model/gltf-binary") { found = n.path("url").asText(); return }
                    n.fields().forEach { walk(it.value) }
                } else if (n.isArray) n.forEach(::walk)
            }
            walk(result)
            return found
        }

        private fun looksGlb(n: JsonNode): Boolean {
            val type = n.path("content_type").asText("")
            val name = (n.path("file_name").asText("") + " " + n.path("url").asText("")).lowercase()
            return type == "model/gltf-binary" || type.isEmpty() && name.contains(".glb") || name.contains(".glb")
        }
    }

    private data class Cached(val at: Instant, val list: List<FalModel>)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    /** A new key: the prices (asked for with the key) are read again. */
    fun forget() = cache.clear()

    /** The models of a kind (`text` / `image`), in fal's order (Trending), with their prices – kept an hour. */
    @Synchronized
    fun list(mode: String, refresh: Boolean = false): List<FalModel> {
        val category = CATEGORIES[mode] ?: throw ModelRequestException("Nieznany rodzaj modeli: $mode")
        cache[mode]?.takeIf { !refresh && it.at.isAfter(Instant.now().minus(Duration.ofMinutes(60))) }?.let { return it.list }
        val key = settings.key()
        val raw = mutableListOf<JsonNode>()
        var cursor: String? = null
        // fal gives 10 models a page with their schemas – 120 at most (image-to-3d had 48 in 2026-12)
        for (page in 0 until 12) {
            val res = client.models(key, category, cursor)
            raw += res.path("models").toList()
            cursor = res.path("next_cursor").takeIf { it.isTextual }?.asText()
            if (cursor == null || !res.path("has_more").asBoolean(true)) break
        }
        val list = models(raw, key, mode)
        cache[mode] = Cached(Instant.now(), list)
        return list
    }

    /** One model (the chosen one) – from the cached list, else asked for by its id. */
    fun find(endpointId: String, mode: String): FalModel {
        runCatching { list(mode) }.getOrNull()?.firstOrNull { it.endpointId == endpointId }?.let { return it }
        val res = client.modelsById(settings.key(), listOf(endpointId))
        return models(res.path("models").toList(), settings.key(), mode).firstOrNull()
            ?: throw ModelRequestException("fal.ai nie zna modelu $endpointId – wybierz inny w Ustawieniach AI (sekcja „Modele 3D”).")
    }

    private fun models(raw: List<JsonNode>, key: String?, mode: String): List<FalModel> {
        val prices = HashMap<String, Pair<Double, String>>()
        if (key != null) {
            for (chunk in raw.map { it.path("endpoint_id").asText() }.filter { it.isNotEmpty() }.chunked(50)) {
                runCatching { client.prices(key, chunk) }.getOrNull()?.path("prices")?.forEach { p ->
                    prices[p.path("endpoint_id").asText()] = p.path("unit_price").asDouble() to p.path("unit").asText("")
                }
            }
        }
        return raw.mapIndexedNotNull { i, n ->
            val id = n.path("endpoint_id").asText("").ifEmpty { return@mapIndexedNotNull null }
            val meta = n.path("metadata")
            val schema = n.path("openapi").takeIf { it.isObject && !it.has("error") }
            if (schema != null && !givesModel(schema)) return@mapIndexedNotNull null
            val caps = schema?.let(::capabilities) ?: FalCapabilities()
            // a model taking neither a description nor photos is no use here
            if (mode == "text" && !caps.text || mode == "image" && caps.images == 0) return@mapIndexedNotNull null
            val name = meta.path("display_name").asText(id)
            val (unitPrice, unit) = prices[id] ?: (null to null)
            val perGeneration = unitPrice?.takeIf { unit?.lowercase()?.trim() in PER_GENERATION }
            FalModel(
                endpointId = id,
                name = name,
                owner = id.substringBefore('/').let { if (it == "fal-ai") id.split('/').getOrNull(1) ?: it else it },
                description = meta.path("description").asText("").take(400),
                category = meta.path("category").asText(CATEGORIES[mode]!!),
                rank = i + 1,
                thumbnail = meta.path("thumbnail_url").asText("").ifEmpty { null },
                recommended = id in RECOMMENDED,
                deprecated = meta.path("status").asText() == "deprecated",
                capabilities = caps,
                unitPrice = unitPrice,
                unit = unit,
                estimate = knownPrice(id, "standard") ?: perGeneration,
            )
        }.mapIndexed { i, m -> m.copy(rank = i + 1) } // fal's order among the models shown
    }

    /** USD of one generation of a model at a quality, or null when it can't be told. */
    fun estimate(m: FalModel, quality: String, images: Int = 1): Double? =
        knownPrice(m.endpointId, quality, images)
            ?: m.unitPrice?.takeIf { m.unit?.lowercase()?.trim() in PER_GENERATION }
}
