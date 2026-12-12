package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * What is kept in `<data-dir>/ai-settings.json` – the API keys only encrypted (`SecretCipher`). The fields of the
 * Claude API (Anthropic directly) are as before; OpenRouter has its own key and model.
 */
data class StoredAiSettings(
    val enabled: Boolean = false,
    /** Where the requests go: [AiSettingsService.ANTHROPIC] (the Claude API) or [AiSettingsService.OPENROUTER]. */
    val provider: String = AiSettingsService.ANTHROPIC,
    /** The Claude model (Anthropic directly). */
    val model: String = AiModels.DEFAULT,
    val apiKeyEncrypted: String? = null,
    val apiKeyHint: String? = null,
    /** The OpenRouter model (`company/model`, e.g. `anthropic/claude-sonnet-5.5`). */
    val openRouterModel: String = AiSettingsService.OPENROUTER_DEFAULT_MODEL,
    val openRouterKeyEncrypted: String? = null,
    val openRouterKeyHint: String? = null,
    /** OpenRouter: only providers that do not store / train on the requests (`provider.data_collection: deny`). */
    val openRouterNoDataCollection: Boolean = true,
    /** The image model of the visualisations (OpenRouter's Image API – also when the chats go to Anthropic directly). */
    val openRouterImageModel: String = AiSettingsService.OPENROUTER_DEFAULT_IMAGE_MODEL,
    val updatedAt: Instant? = null,
)

/**
 * Settings of the AI features (one user, one installation – a small JSON file next to `secret.key`). The keys can
 * also come from the environment (`ANTHROPIC_API_KEY`, `OPENROUTER_API_KEY`); the API never returns a key itself,
 * only a hint (`sk-ant-…1234`, `sk-or-…1234`).
 */
@Service
class AiSettingsService(
    private val cipher: SecretCipher,
    private val mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${ANTHROPIC_API_KEY:}") keyFromEnvironment: String,
    @Value("\${OPENROUTER_API_KEY:}") openRouterKeyFromEnvironment: String = "",
) {
    enum class KeySource { SETTINGS, ENVIRONMENT, NONE }

    data class KeyView(val configured: Boolean, val hint: String?, val source: KeySource)

    data class View(
        val enabled: Boolean,
        val provider: String,
        /** The Claude model (Anthropic directly). */
        val model: String,
        /** The key of the provider in use is there (the chats can work). */
        val apiKeyConfigured: Boolean,
        /** The Claude API key (Anthropic directly). */
        val apiKeyHint: String?,
        val apiKeySource: KeySource,
        val anthropicKey: KeyView,
        val availableModels: List<AiModels.ModelOption>,
        /** The day the prices of the Claude models were taken (the cost shown in the chats is an estimate from them). */
        val pricesAsOf: String = AiModels.PRICES_AS_OF,
        val openRouterModel: String,
        val openRouterKey: KeyView,
        val openRouterNoDataCollection: Boolean,
        /** The model the chats use now (of the provider in use). */
        val activeModel: String,
        /** The image model of the visualisations (always OpenRouter). */
        val openRouterImageModel: String = OPENROUTER_DEFAULT_IMAGE_MODEL,
    )

    /** What a call needs: the provider, its key and model. */
    data class AiConfig(
        val apiKey: String,
        val model: String,
        val provider: String = ANTHROPIC,
        val noDataCollection: Boolean = true,
    ) {
        val openRouter: Boolean get() = provider == OPENROUTER
    }

    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("ai-settings.json")
    private val environmentKey = keyFromEnvironment.trim()
    private val environmentOpenRouterKey = openRouterKeyFromEnvironment.trim()
    private val lock = Any()

    fun view(): View {
        val s = read()
        val anthropic = keyView(s.apiKeyEncrypted, s.apiKeyHint, environmentKey)
        val openRouter = keyView(s.openRouterKeyEncrypted, s.openRouterKeyHint, environmentOpenRouterKey)
        val active = if (s.provider == OPENROUTER) openRouter else anthropic
        return View(
            enabled = s.enabled,
            provider = s.provider,
            model = s.model,
            apiKeyConfigured = active.configured,
            apiKeyHint = anthropic.hint,
            apiKeySource = anthropic.source,
            anthropicKey = anthropic,
            availableModels = AiModels.AVAILABLE,
            openRouterModel = s.openRouterModel,
            openRouterKey = openRouter,
            openRouterNoDataCollection = s.openRouterNoDataCollection,
            activeModel = if (s.provider == OPENROUTER) s.openRouterModel else s.model,
            openRouterImageModel = s.openRouterImageModel,
        )
    }

    /**
     * @param apiKey / openRouterApiKey null = unchanged, "" = remove the saved key, another value = a new key
     * @param provider / openRouterModel / openRouterNoDataCollection null = unchanged
     */
    fun update(
        enabled: Boolean,
        model: String,
        apiKey: String?,
        provider: String? = null,
        openRouterModel: String? = null,
        openRouterApiKey: String? = null,
        openRouterNoDataCollection: Boolean? = null,
        openRouterImageModel: String? = null,
    ): View {
        if (!AiModels.isKnown(model)) throw AiRequestException("Nieznany model: $model")
        if (openRouterImageModel != null && !OPENROUTER_MODEL_ID.matches(openRouterImageModel)) throw AiRequestException("Zły identyfikator modelu obrazu: ${openRouterImageModel.take(80)}")
        if (provider != null && provider !in PROVIDERS) throw AiRequestException("Nieznany dostawca: ${provider.take(40)}")
        if (openRouterModel != null && !OPENROUTER_MODEL_ID.matches(openRouterModel)) throw AiRequestException("Zły identyfikator modelu OpenRouter: ${openRouterModel.take(80)}")
        synchronized(lock) {
            var s = read().copy(enabled = enabled, model = model, updatedAt = Instant.now())
            if (provider != null) s = s.copy(provider = provider)
            if (openRouterModel != null) s = s.copy(openRouterModel = openRouterModel)
            if (openRouterNoDataCollection != null) s = s.copy(openRouterNoDataCollection = openRouterNoDataCollection)
            if (openRouterImageModel != null) s = s.copy(openRouterImageModel = openRouterImageModel)
            if (apiKey != null) {
                val (encrypted, hint) = newKey(apiKey, "To nie wygląda na klucz API Anthropic (zwykle zaczyna się od sk-ant-).")
                s = s.copy(apiKeyEncrypted = encrypted, apiKeyHint = hint)
            }
            if (openRouterApiKey != null) {
                val (encrypted, hint) = newKey(openRouterApiKey, "To nie wygląda na klucz API OpenRouter (zwykle zaczyna się od sk-or-).")
                s = s.copy(openRouterKeyEncrypted = encrypted, openRouterKeyHint = hint)
            }
            write(s)
        }
        return view()
    }

    /** The Claude API key: saved in the settings, else from `ANTHROPIC_API_KEY`. */
    fun apiKey(): String? {
        val s = read()
        if (s.apiKeyEncrypted != null) return cipher.decrypt(s.apiKeyEncrypted)
        return environmentKey.ifEmpty { null }
    }

    /** The OpenRouter key: saved in the settings, else from `OPENROUTER_API_KEY`. */
    fun openRouterKey(): String? {
        val s = read()
        if (s.openRouterKeyEncrypted != null) return cipher.decrypt(s.openRouterKeyEncrypted)
        return environmentOpenRouterKey.ifEmpty { null }
    }

    /** Settings for a call; an exception with a message for the user when AI is off or there is no key. */
    fun requireReady(): AiConfig {
        val s = read()
        if (!s.enabled) throw AiNotConfiguredException("Funkcje AI są wyłączone. Włącz je w Ustawieniach AI.")
        if (s.provider == OPENROUTER) {
            val key = openRouterKey() ?: throw AiNotConfiguredException("Brak klucza API OpenRouter. Wpisz go w Ustawieniach AI.")
            return AiConfig(key, s.openRouterModel, OPENROUTER, s.openRouterNoDataCollection)
        }
        val key = apiKey() ?: throw AiNotConfiguredException("Brak klucza API Anthropic. Wpisz go w Ustawieniach AI.")
        return AiConfig(key, s.model)
    }

    /** What the visualisations need: the OpenRouter key and the image model. */
    data class ImageConfig(val apiKey: String, val model: String, val noDataCollection: Boolean)

    /**
     * Settings for an image (the visualisations): AI on and an OpenRouter key – whatever provider the chats use
     * (Anthropic makes no images).
     */
    fun requireImageReady(): ImageConfig {
        val s = read()
        if (!s.enabled) throw AiNotConfiguredException("Funkcje AI są wyłączone. Włącz je w Ustawieniach AI.")
        val key = openRouterKey() ?: throw AiNotConfiguredException("Wizualizacje tworzy model obrazu przez OpenRouter – wpisz klucz API OpenRouter w Ustawieniach AI (sekcja „Wizualizacje”).")
        return ImageConfig(key, s.openRouterImageModel, s.openRouterNoDataCollection)
    }

    private fun newKey(typed: String, notAKey: String): Pair<String?, String?> {
        val trimmed = typed.trim()
        if (trimmed.isEmpty()) return null to null
        if (trimmed.length < 20 || trimmed.any { it.isWhitespace() }) throw AiRequestException(notAKey)
        return cipher.encrypt(trimmed) to hint(trimmed)
    }

    private fun keyView(encrypted: String?, savedHint: String?, fromEnvironment: String) = when {
        encrypted != null -> KeyView(true, savedHint, KeySource.SETTINGS)
        fromEnvironment.isNotEmpty() -> KeyView(true, hint(fromEnvironment), KeySource.ENVIRONMENT)
        else -> KeyView(false, null, KeySource.NONE)
    }

    private fun read(): StoredAiSettings = synchronized(lock) {
        if (!Files.exists(file)) return StoredAiSettings()
        return try {
            mapper.readValue<StoredAiSettings>(file.toFile())
        } catch (e: Exception) {
            StoredAiSettings()
        }
    }

    private fun write(s: StoredAiSettings) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("ai-settings.json.tmp")
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), s)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val ANTHROPIC = "anthropic"
        const val OPENROUTER = "openrouter"
        val PROVIDERS = setOf(ANTHROPIC, OPENROUTER)
        const val OPENROUTER_DEFAULT_MODEL = "anthropic/claude-sonnet-5.5"
        /** Nano Banana 2: realistic, 14 reference images, a moderate price per image. */
        const val OPENROUTER_DEFAULT_IMAGE_MODEL = "google/gemini-3.1-flash-image"
        /** `company/model`, a variant after a colon (`:free`). */
        val OPENROUTER_MODEL_ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._~-]{0,127}(:[a-z0-9-]{1,32})?$")

        /** sk-ant-api03-abc…xyz9 → "sk-ant-…xyz9": enough to recognise the key, reveals nothing. */
        fun hint(key: String) = if (key.length < 12) "…" else key.take(7).let { if (it.startsWith("sk-or-v")) "sk-or-" else it } + "…" + key.takeLast(4)
    }
}
