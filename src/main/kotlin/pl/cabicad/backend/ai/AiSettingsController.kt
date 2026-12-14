package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Locale

/** AI settings (OpenRouter – the only provider). The API key is only written; the API never returns it (only a hint sk-or-…1234). */
@RestController
@RequestMapping("/api/settings/ai")
class AiSettingsController(
    private val service: AiSettingsService,
    private val openRouter: OpenRouterClient,
    private val openRouterModels: OpenRouterModels,
    private val imageModels: OpenRouterImageModels,
) {

    data class UpdateRequest(
        val enabled: Boolean,
        val openRouterModel: String? = null,
        val openRouterApiKey: String? = null,
        val openRouterNoDataCollection: Boolean? = null,
        val openRouterImageModel: String? = null,
    )

    data class TestRequest(val apiKey: String? = null)
    data class TestResult(val ok: Boolean, val message: String)
    data class ModelsResponse(val models: List<OpenRouterModels.Model>, val fetchedAt: String)
    data class ImageModelsResponse(val models: List<OpenRouterImageModels.ImageModel>, val fetchedAt: String)

    @GetMapping
    fun get() = service.view()

    /** openRouterApiKey: null = unchanged, "" = remove the saved key; the other fields null = unchanged. */
    @PutMapping
    fun update(@RequestBody r: UpdateRequest) =
        service.update(r.enabled, r.openRouterModel, r.openRouterApiKey, r.openRouterNoDataCollection, r.openRouterImageModel)

    /** Checks the OpenRouter key at no cost (GET /v1/key – also its limit and usage): the one typed in the form, else the saved one. */
    @PostMapping("/test")
    fun test(@RequestBody(required = false) request: TestRequest?): TestResult {
        val key = request?.apiKey?.trim().orEmpty().ifEmpty { service.openRouterKey() } ?: return TestResult(false, "Brak klucza API OpenRouter. Wpisz klucz w polu powyżej.")
        return try {
            val info = openRouter.keyInfo(key)
            val usd = { x: Double -> String.format(Locale.forLanguageTag("pl-PL"), "%.2f $", x) }
            val limit = info.path("limit").takeIf { it.isNumber }?.asDouble()
            val remaining = info.path("limit_remaining").takeIf { it.isNumber }?.asDouble()
            val usage = info.path("usage").asDouble(0.0)
            val credit = if (limit != null && remaining != null) " Limit klucza: ${usd(limit)}, pozostało ${usd(remaining)}." else ""
            TestResult(true, "Połączenie działa, klucz OpenRouter jest prawidłowy. Zużycie: ${usd(usage)}.$credit")
        } catch (e: AiApiException) {
            TestResult(false, e.message ?: "Błąd OpenRouter.")
        }
    }

    /**
     * The OpenRouter models the assistants can use (reading files and images, calling tools), in OpenRouter's order of
     * popularity, with their company, prices per million tokens, the free variants and the recommended ones marked.
     */
    @GetMapping("/openrouter/models")
    fun openRouterModels(@RequestParam(required = false, defaultValue = "false") refresh: Boolean): ModelsResponse {
        val catalog = openRouterModels.catalog(refresh)
        return ModelsResponse(catalog.models, catalog.fetchedAt.toString())
    }

    /**
     * The image models of OpenRouter's Image API for the visualisations (taking reference images – the screenshot of
     * the scene is one), in OpenRouter's order of popularity, with the price (per image / megapixel / tokens), the
     * number of reference images, the resolutions; the recommended ones marked.
     */
    @GetMapping("/openrouter/image-models")
    fun openRouterImageModels(@RequestParam(required = false, defaultValue = "false") refresh: Boolean): ImageModelsResponse {
        val catalog = imageModels.catalog(refresh)
        return ImageModelsResponse(catalog.models, catalog.fetchedAt.toString())
    }
}
