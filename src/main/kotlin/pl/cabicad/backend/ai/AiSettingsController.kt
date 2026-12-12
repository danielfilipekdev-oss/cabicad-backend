package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Locale

/** AI settings. The API keys are only written; the API never returns them (only a hint sk-ant-…1234 / sk-or-…1234). */
@RestController
@RequestMapping("/api/settings/ai")
class AiSettingsController(
    private val service: AiSettingsService,
    private val client: ClaudeClient,
    private val openRouter: OpenRouterClient,
    private val openRouterModels: OpenRouterModels,
    private val imageModels: OpenRouterImageModels,
) {

    data class UpdateRequest(
        val enabled: Boolean,
        val model: String,
        val apiKey: String? = null,
        val provider: String? = null,
        val openRouterModel: String? = null,
        val openRouterApiKey: String? = null,
        val openRouterNoDataCollection: Boolean? = null,
        val openRouterImageModel: String? = null,
    )

    data class TestRequest(val apiKey: String? = null, val provider: String? = null)
    data class TestResult(val ok: Boolean, val message: String)
    data class ModelsResponse(val models: List<OpenRouterModels.Model>, val fetchedAt: String)
    data class ImageModelsResponse(val models: List<OpenRouterImageModels.ImageModel>, val fetchedAt: String)

    @GetMapping
    fun get() = service.view()

    /** apiKey / openRouterApiKey: null = unchanged, "" = remove the saved key; the other fields null = unchanged. */
    @PutMapping
    fun update(@RequestBody r: UpdateRequest) =
        service.update(r.enabled, r.model, r.apiKey, r.provider, r.openRouterModel, r.openRouterApiKey, r.openRouterNoDataCollection, r.openRouterImageModel)

    /**
     * Checks a key at no cost – the one typed in the form, else the saved one: the Claude API (GET /v1/models) or
     * OpenRouter (GET /v1/key – also its limit and usage).
     */
    @PostMapping("/test")
    fun test(@RequestBody(required = false) request: TestRequest?): TestResult {
        val typed = request?.apiKey?.trim().orEmpty()
        if (request?.provider == AiSettingsService.OPENROUTER) {
            val key = typed.ifEmpty { service.openRouterKey() } ?: return TestResult(false, "Brak klucza API OpenRouter. Wpisz klucz w polu powyżej.")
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
        val key = typed.ifEmpty { service.apiKey() } ?: return TestResult(false, "Brak klucza API. Wpisz klucz w polu powyżej.")
        return try {
            client.verifyKey(key)
            TestResult(true, "Połączenie działa, klucz API Anthropic jest prawidłowy.")
        } catch (e: AiApiException) {
            TestResult(false, e.message ?: "Błąd API Anthropic.")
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
