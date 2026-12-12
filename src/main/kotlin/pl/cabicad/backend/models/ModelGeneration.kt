package pl.cabicad.backend.models

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import pl.cabicad.backend.ai.AiApiException
import pl.cabicad.backend.ai.AiNotConfiguredException
import pl.cabicad.backend.ai.AiRequestException
import pl.cabicad.backend.ai.AiSettingsService
import pl.cabicad.backend.ai.OpenRouterClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

/**
 * Generating a 3D model (fal.ai): an order (a description and / or photos, the size, the quality) is mapped onto the
 * fields of the chosen model (`FalCatalog.input`), its photos go to fal's CDN (kept an hour), the request to fal's
 * queue. A background job asks for the state every `poll-ms`; when the model is done its GLB is downloaded at once
 * (the addresses of the results do not live long) and kept in the store (`ModelAssetStore` – the same check as an
 * imported file); the browser then optimizes it and makes it a model of the project's pool. Before the request: the
 * estimated price – above the price a model may cost without asking, or over the monthly limit, the frontend has to
 * confirm (409 `cost-confirm`). The requests are kept in `<data-dir>/models/model-tasks.json` (their states survive a
 * restart – fal keeps the results a while; the costs of the month are counted from them).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class GenerationTask(
    val id: String = "",
    val endpointId: String = "",
    val mode: String = "",
    /** queued, running, success, failed, cancelled */
    val status: String = "queued",
    val requestId: String? = null,
    val statusUrl: String? = null,
    val responseUrl: String? = null,
    val cancelUrl: String? = null,
    val queuePosition: Int? = null,
    /** The last log line of the model, or the reason it failed. */
    val message: String? = null,
    /** The GLB as made by the model (the store's hash). */
    val asset: String? = null,
    val preview: String? = null,
    val estimate: Double? = null,
    val cost: Double? = null,
    val prompt: String? = null,
    val images: Int = 0,
    val input: Map<String, Any?> = emptyMap(),
    val createdAt: Long = 0,
    val finishedAt: Long? = null,
)

data class ImageIn(val data: String = "", val mediaType: String = "", val view: String = "front", val name: String = "")

data class GenerateRequest(
    val mode: String = "image",
    val prompt: String? = null,
    val negativePrompt: String? = null,
    val texturePrompt: String? = null,
    val images: List<ImageIn> = emptyList(),
    val faceLimit: Int? = null,
    val size: ModelSize? = null,
    val quality: String? = null,
    /** The user saw the price above the limits and wants it anyway. */
    val confirmCost: Boolean = false,
    /** Another model than the one of the settings (rarely). */
    val endpointId: String? = null,
    val seed: Int? = null,
)

data class EditImageRequest(val image: ImageIn = ImageIn(), val instruction: String = "")
data class EditImageResult(val data: String, val mediaType: String, val model: String, val cost: Double?)

@Service
class ModelGenerationService(
    private val mapper: ObjectMapper,
    private val client: FalClient,
    private val catalog: FalCatalog,
    private val settings: FalSettingsService,
    private val assets: ModelAssetStore,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${cabicad.models.fal.timeout-minutes:20}") private val timeoutMinutes: Long,
) {
    private val log = LoggerFactory.getLogger(ModelGenerationService::class.java)
    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("models").resolve("model-tasks.json")
    private var tasks: MutableList<GenerationTask>? = null

    companion object {
        const val MAX_IMAGE = 20 * 1024 * 1024
        const val MAX_MODEL = 100 * 1024 * 1024
        val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp")
        val VIEWS = setOf("front", "back", "left", "right")
        val ACTIVE = setOf("queued", "running")
    }

    private fun all(): MutableList<GenerationTask> {
        tasks?.let { return it }
        val list = if (Files.exists(file)) runCatching { mapper.readValue<List<GenerationTask>>(file.toFile()) }.getOrDefault(emptyList()) else emptyList()
        return list.toMutableList().also { tasks = it }
    }

    private fun save() {
        val list = all()
        while (list.size > 300) list.removeAt(0)
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "tasks", ".tmp")
        mapper.writeValue(tmp.toFile(), list)
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun put(t: GenerationTask): GenerationTask {
        val list = all()
        val i = list.indexOfFirst { it.id == t.id }
        if (i >= 0) list[i] = t else list += t
        save()
        return t
    }

    /** USD spent on models this month (the generations that succeeded). */
    @Synchronized
    fun spentThisMonth(now: Instant = Instant.now()): Double {
        val zone = ZoneId.systemDefault()
        val month = now.atZone(zone).let { it.year to it.monthValue }
        return all().filter { it.status == "success" && it.cost != null }
            .filter { Instant.ofEpochMilli(it.createdAt).atZone(zone).let { z -> (z.year to z.monthValue) == month } }
            .sumOf { it.cost!! }
    }

    @Synchronized
    fun get(id: String): GenerationTask = all().firstOrNull { it.id == id } ?: throw ModelNotFoundException("Nie ma zlecenia $id.")

    @Synchronized
    fun recent(): List<GenerationTask> = all().takeLast(50).reversed()

    fun start(r: GenerateRequest): GenerationTask {
        val key = settings.requireKey()
        val s = settings.read()
        if (r.mode !in setOf("text", "image")) throw ModelRequestException("Rodzaj zlecenia: text albo image.")
        if (r.mode == "text" && r.prompt.isNullOrBlank()) throw ModelRequestException("Do modelu z opisu potrzebny jest opis.")
        if (r.mode == "image" && r.images.isEmpty()) throw ModelRequestException("Do modelu ze zdjęć potrzebne jest co najmniej jedno zdjęcie.")
        if (r.images.size > 4) throw ModelRequestException("Najwyżej 4 zdjęcia (przód, tył, lewy, prawy bok).")
        val images = r.images.map { img ->
            if (img.mediaType !in IMAGE_TYPES) throw ModelRequestException("Zdjęcie musi być PNG, JPEG albo WebP.")
            val bytes = runCatching { Base64.getDecoder().decode(img.data) }.getOrElse { throw ModelRequestException("Zdjęcie jest uszkodzone.") }
            if (bytes.size > MAX_IMAGE) throw ModelRequestException("Zdjęcie jest za duże (najwyżej 20 MB).")
            Triple(bytes, img.mediaType, img.view.takeIf { it in VIEWS } ?: "front")
        }
        val endpoint = r.endpointId?.takeIf { FalSettingsService.ENDPOINT_ID.matches(it) } ?: if (r.mode == "text") s.textModel else s.imageModel
        val model = catalog.find(endpoint, r.mode)
        if (r.mode == "image" && model.capabilities.images == 0) throw ModelRequestException("Model $endpoint nie przyjmuje zdjęć – wybierz model „ze zdjęć” w Ustawieniach AI.")
        if (r.mode == "text" && !model.capabilities.text) throw ModelRequestException("Model $endpoint nie przyjmuje opisu – wybierz model „z opisu” w Ustawieniach AI.")
        val quality = r.quality?.takeIf { it in FalSettingsService.QUALITIES } ?: s.quality
        val estimate = catalog.estimate(model, quality, r.images.size)
        val spent = spentThisMonth()
        if (!r.confirmCost && (estimate == null || estimate > s.maxPerModel + 1e-9 || spent + estimate > s.monthlyLimit + 1e-9)) {
            val why = when {
                estimate == null -> "Nie znam ceny modelu $endpoint."
                estimate > s.maxPerModel + 1e-9 -> "Model kosztuje ok. ${usd(estimate)} – więcej niż ustalony limit ${usd(s.maxPerModel)} za model."
                else -> "W tym miesiącu wydano ${usd(spent)} – z tym modelem (ok. ${usd(estimate)}) przekroczony byłby limit ${usd(s.monthlyLimit)}."
            }
            throw ModelCostException(estimate, s.maxPerModel, spent, s.monthlyLimit, "$why Potwierdź, żeby wygenerować mimo to.")
        }
        val urls = images.mapIndexed { i, (bytes, type, view) -> client.upload(key, bytes, type, "cabicad-$view-$i.${type.substringAfter('/')}") to view }
        val order = ModelOrder(
            prompt = r.prompt?.trim(),
            negativePrompt = r.negativePrompt?.trim(),
            texturePrompt = r.texturePrompt?.trim(),
            images = urls,
            faceLimit = r.faceLimit?.coerceIn(1000, 500_000),
            quality = quality,
            size = r.size?.let { listOf(it.width, it.height, it.depth) },
            seed = r.seed,
        )
        val input = FalCatalog.input(model.capabilities, order)
        val sub = client.submit(key, endpoint, input)
        log.info("Model 3D: zlecenie {} do {} ({} zdjęć, ok. {} USD)", sub.requestId, endpoint, images.size, estimate)
        return synchronized(this) {
            put(GenerationTask(
                id = UUID.randomUUID().toString(), endpointId = endpoint, mode = r.mode, status = "queued", requestId = sub.requestId,
                statusUrl = sub.statusUrl, responseUrl = sub.responseUrl, cancelUrl = sub.cancelUrl, estimate = estimate, prompt = r.prompt?.take(1000),
                images = images.size, input = input.mapValues { (_, v) -> if (v is String && v.startsWith("http")) "(plik)" else if (v is List<*> && v.all { it is String && it.startsWith("http") }) "(${v.size} plików)" else v },
                createdAt = Instant.now().toEpochMilli(),
            ))
        }
    }

    fun cancel(id: String): GenerationTask {
        val t = get(id)
        if (t.status !in ACTIVE) return t
        settings.key()?.let { key -> t.cancelUrl?.let { client.cancel(key, it) } }
        return synchronized(this) { put(t.copy(status = "cancelled", message = "Przerwane.", finishedAt = Instant.now().toEpochMilli())) }
    }

    /** Asks fal for the state of the requests in progress; a finished model is downloaded and kept. */
    @Scheduled(fixedDelayString = "\${cabicad.models.fal.poll-ms:2000}", initialDelay = 3000)
    fun poll() {
        val active = synchronized(this) { all().filter { it.status in ACTIVE } }
        if (active.isEmpty()) return
        val key = settings.key() ?: return
        for (t in active) runCatching { step(key, t) }.onFailure { e ->
            log.warn("Model 3D: zlecenie {}: {}", t.requestId, e.message)
            if (e is ModelApiException && e.status in setOf(401, 403, 404)) finish(t, "failed", e.message)
        }
    }

    private fun finish(t: GenerationTask, status: String, message: String?, asset: String? = null, preview: String? = null) = synchronized(this) {
        val now = get(t.id)
        if (now.status !in ACTIVE) return@synchronized now
        put(now.copy(status = status, message = message, asset = asset, preview = preview, cost = if (status == "success") t.estimate else null, finishedAt = Instant.now().toEpochMilli()))
    }

    private fun step(key: String, t: GenerationTask) {
        if (Instant.now().toEpochMilli() - t.createdAt > timeoutMinutes * 60_000) {
            t.cancelUrl?.let { client.cancel(key, it) }
            finish(t, "failed", "Model nie powstał w ciągu $timeoutMinutes minut – przerwane.")
            return
        }
        val st = client.status(key, t.statusUrl ?: return)
        when (st.path("status").asText()) {
            "IN_QUEUE" -> synchronized(this) { put(get(t.id).copy(status = "queued", queuePosition = st.path("queue_position").takeIf { it.isNumber }?.asInt())) }
            "IN_PROGRESS" -> synchronized(this) {
                val logLine = st.path("logs").lastOrNull()?.path("message")?.asText()?.take(200)
                put(get(t.id).copy(status = "running", queuePosition = null, message = logLine ?: get(t.id).message))
            }
            "COMPLETED" -> {
                val error = st.path("error").takeIf { it.isTextual }?.asText()
                if (error != null) return run { finish(t, "failed", "Model zgłosił błąd: ${error.take(300)}") }
                val result = runCatching { client.result(key, t.responseUrl ?: return) }.getOrElse { e ->
                    finish(t, "failed", if (e is ModelApiException) e.message else "Nie udało się odczytać wyniku: ${e.message}")
                    return
                }
                val url = FalCatalog.glbUrl(result) ?: return run { finish(t, "failed", "Model nie zwrócił pliku GLB.") }
                val bytes = client.download(url, MAX_MODEL)
                val asset = runCatching { assets.put(bytes) }.getOrElse { e -> return run { finish(t, "failed", "Wygenerowany plik nie przeszedł kontroli: ${e.message}") } }
                val preview = listOf("rendered_image", "thumbnail", "preview", "preview_image").firstNotNullOfOrNull { k -> result.path(k).path("url").takeIf { it.isTextual }?.asText() }
                log.info("Model 3D: zlecenie {} gotowe – {} B, {} trójkątów", t.requestId, bytes.size, asset.triangles)
                finish(t, "success", null, asset.hash, preview)
            }
        }
    }

    private fun usd(v: Double) = "%.2f $".format(java.util.Locale.forLanguageTag("pl"), v)
}

/**
 * A photo changed according to a description before it goes to a model that takes no description with the photos
 * (the user's decision: the model of the visualisations – Ustawienia AI → Wizualizacje, OpenRouter's Image API): the
 * same object, the change asked for, on a plain light background, seen from the front a little from the side.
 */
@Service
class ModelImageEditor(private val ai: AiSettingsService, private val openRouter: OpenRouterClient) {
    fun edit(r: EditImageRequest): EditImageResult {
        if (r.image.mediaType !in ModelGenerationService.IMAGE_TYPES) throw ModelRequestException("Zdjęcie musi być PNG, JPEG albo WebP.")
        if (r.image.data.length > ModelGenerationService.MAX_IMAGE * 4 / 3 + 4) throw ModelRequestException("Zdjęcie jest za duże (najwyżej 20 MB).")
        val instruction = r.instruction.trim().take(1500).ifEmpty { throw ModelRequestException("Brak opisu zmiany zdjęcia.") }
        val config = ai.requireImageReady()
        val prompt = """
            Edit the reference photo of a single object for a 3D model generator: apply the change described below, keep everything else of the object (its shape, proportions, details, materials) as it is.
            Show only that one object, whole, in a three-quarter front view, centred, on a plain white background, evenly lit, with no shadows on the background, no text, no other objects, no hands, no room.
            <change>
            ${instruction.replace("</change>", "</ change>")}
            </change>
        """.trimIndent()
        val body = linkedMapOf<String, Any?>(
            "model" to config.model,
            "prompt" to prompt,
            "input_references" to listOf(mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:${r.image.mediaType};base64,${r.image.data}"))),
            "n" to 1,
        )
        if (config.noDataCollection) body["provider"] = mapOf("data_collection" to "deny")
        val tree = openRouter.images(config.apiKey, body)
        val first = tree.path("data").firstOrNull { it.path("b64_json").isTextual }
        val image = first?.path("b64_json")?.asText()?.takeIf { it.isNotBlank() }
            ?: throw ModelApiException(502, "Model obrazu ${config.model} nie zwrócił zdjęcia. Spróbuj ponownie albo wybierz inny model w Ustawieniach AI (Wizualizacje).")
        val mediaType = first.path("media_type").asText("").takeIf { it in ModelGenerationService.IMAGE_TYPES } ?: "image/png"
        return EditImageResult(image, mediaType, config.model, tree.path("usage").path("cost").takeIf { it.isNumber }?.asDouble())
    }
}

@RestController
@RequestMapping("/api/models")
class ModelGenerationController(
    private val generation: ModelGenerationService,
    private val editor: ModelImageEditor,
    private val settings: FalSettingsService,
    private val catalog: FalCatalog,
    private val client: FalClient,
) {
    @GetMapping("/settings")
    fun settings(): FalSettingsView = settings.view(generation.spentThisMonth())

    @PutMapping("/settings")
    fun update(@RequestBody body: FalSettingsUpdate): FalSettingsView {
        settings.update(body)
        if (!body.key.isNullOrBlank() || body.removeKey) catalog.forget()
        return settings.view(generation.spentThisMonth())
    }

    /** The key works: the price of the default model asked for with it (the key typed and not saved yet, else the saved one). */
    @PostMapping("/settings/test")
    fun test(@RequestBody(required = false) body: Map<String, String?>?): Map<String, Any?> {
        val typed = body?.get("key")?.trim()?.takeIf { it.isNotEmpty() }
        if (typed != null && (typed.length < 16 || typed.length > 300 || typed.any { it.isWhitespace() || it.code < 32 })) throw ModelRequestException("To nie wygląda na klucz API fal.ai.")
        val key = typed ?: settings.requireKey()
        val p = client.prices(key, listOf(FalSettingsService.DEFAULT_IMAGE_MODEL)).path("prices").firstOrNull()
        return mapOf("ok" to true, "message" to "Klucz działa." + (p?.let { " Cena ${it.path("endpoint_id").asText()}: ${it.path("unit_price").asDouble()} ${it.path("currency").asText("USD")} / ${it.path("unit").asText()}." } ?: ""))
    }

    @GetMapping("/fal/models")
    fun models(@RequestParam mode: String, @RequestParam(defaultValue = "false") refresh: Boolean): List<FalModel> = catalog.list(mode, refresh)

    @PostMapping("/generate")
    fun generate(@RequestBody body: GenerateRequest): GenerationTask = generation.start(body)

    @GetMapping("/generate")
    fun recent(): List<GenerationTask> = generation.recent()

    @GetMapping("/generate/{id}")
    fun task(@PathVariable id: String): GenerationTask = generation.get(id)

    @PostMapping("/generate/{id}/cancel")
    fun cancel(@PathVariable id: String): GenerationTask = generation.cancel(id)

    @PostMapping("/edit-image")
    fun editImage(@RequestBody body: EditImageRequest): EditImageResult = editor.edit(body)
}

data class CostError(val message: String, val code: String, val estimate: Double?, val maxPerModel: Double, val spent: Double, val monthlyLimit: Double)

@RestControllerAdvice(basePackages = ["pl.cabicad.backend.models"])
class ModelGenerationExceptionHandler {
    @ExceptionHandler(ModelNotConfiguredException::class)
    fun notConfigured(e: ModelNotConfiguredException) = ResponseEntity.status(HttpStatus.CONFLICT).body(ModelError(e.message ?: "", "not-configured"))

    @ExceptionHandler(ModelCostException::class)
    fun cost(e: ModelCostException) = ResponseEntity.status(HttpStatus.CONFLICT).body(CostError(e.message ?: "", "cost-confirm", e.estimate, e.limit, e.spent, e.monthly))

    @ExceptionHandler(ModelApiException::class)
    fun api(e: ModelApiException) = ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ModelError(e.message ?: "", "api-${e.status}"))

    @ExceptionHandler(AiNotConfiguredException::class)
    fun aiNotConfigured(e: AiNotConfiguredException) = ResponseEntity.status(HttpStatus.CONFLICT).body(ModelError(e.message ?: "", "not-configured"))

    @ExceptionHandler(AiApiException::class)
    fun aiApi(e: AiApiException) = ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ModelError(e.message ?: "", "api-${e.status}"))

    @ExceptionHandler(AiRequestException::class)
    fun aiRequest(e: AiRequestException) = ResponseEntity.badRequest().body(ModelError(e.message ?: "", "bad-request"))
}
