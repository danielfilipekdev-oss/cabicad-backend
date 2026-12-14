package pl.cabicad.backend.ai

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant

/**
 * What is kept in `<data-dir>/ai-settings.json` – the API key only encrypted (`SecretCipher`). All the models go
 * through OpenRouter; the fields of the former direct Claude API (`provider`, `model`, `apiKeyEncrypted`, …) in an
 * older file are ignored and gone with the next save.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class StoredAiSettings(
    val enabled: Boolean = false,
    /** The model of the assistants (`company/model`, e.g. `anthropic/claude-sonnet-5.5`). */
    val openRouterModel: String = AiSettingsService.OPENROUTER_DEFAULT_MODEL,
    val openRouterKeyEncrypted: String? = null,
    val openRouterKeyHint: String? = null,
    /** Only providers that do not store / train on the requests (`provider.data_collection: deny`). */
    val openRouterNoDataCollection: Boolean = true,
    /** The image model of the visualisations (OpenRouter's Image API). */
    val openRouterImageModel: String = AiSettingsService.OPENROUTER_DEFAULT_IMAGE_MODEL,
    val updatedAt: Instant? = null,
)

/**
 * Settings of the AI features (one user, one installation – a small JSON file next to `secret.key`). One provider:
 * OpenRouter (one key, models of many companies). The key can also come from the environment (`OPENROUTER_API_KEY`);
 * the API never returns it, only a hint (`sk-or-…1234`).
 */
@Service
class AiSettingsService(
    private val cipher: SecretCipher,
    private val mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${OPENROUTER_API_KEY:}") openRouterKeyFromEnvironment: String = "",
) {
    enum class KeySource { SETTINGS, ENVIRONMENT, NONE }

    data class KeyView(val configured: Boolean, val hint: String?, val source: KeySource)

    data class View(
        val enabled: Boolean,
        /** The model of the assistants. */
        val openRouterModel: String,
        val openRouterKey: KeyView,
        val openRouterNoDataCollection: Boolean,
        /** The image model of the visualisations. */
        val openRouterImageModel: String,
    )

    /** What a call needs: the OpenRouter key and the model. */
    data class AiConfig(
        val apiKey: String,
        val model: String,
        val noDataCollection: Boolean = true,
    )

    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("ai-settings.json")
    private val environmentKey = openRouterKeyFromEnvironment.trim()
    private val lock = Any()

    fun view(): View {
        val s = read()
        return View(
            enabled = s.enabled,
            openRouterModel = s.openRouterModel,
            openRouterKey = keyView(s.openRouterKeyEncrypted, s.openRouterKeyHint),
            openRouterNoDataCollection = s.openRouterNoDataCollection,
            openRouterImageModel = s.openRouterImageModel,
        )
    }

    /**
     * @param openRouterApiKey null = unchanged, "" = remove the saved key, another value = a new key
     * @param openRouterModel / openRouterNoDataCollection / openRouterImageModel null = unchanged
     */
    fun update(
        enabled: Boolean,
        openRouterModel: String? = null,
        openRouterApiKey: String? = null,
        openRouterNoDataCollection: Boolean? = null,
        openRouterImageModel: String? = null,
    ): View {
        if (openRouterModel != null && !OPENROUTER_MODEL_ID.matches(openRouterModel)) throw AiRequestException("Zły identyfikator modelu OpenRouter: ${openRouterModel.take(80)}")
        if (openRouterImageModel != null && !OPENROUTER_MODEL_ID.matches(openRouterImageModel)) throw AiRequestException("Zły identyfikator modelu obrazu: ${openRouterImageModel.take(80)}")
        synchronized(lock) {
            var s = read().copy(enabled = enabled, updatedAt = Instant.now())
            if (openRouterModel != null) s = s.copy(openRouterModel = openRouterModel)
            if (openRouterNoDataCollection != null) s = s.copy(openRouterNoDataCollection = openRouterNoDataCollection)
            if (openRouterImageModel != null) s = s.copy(openRouterImageModel = openRouterImageModel)
            if (openRouterApiKey != null) {
                val (encrypted, hint) = newKey(openRouterApiKey)
                s = s.copy(openRouterKeyEncrypted = encrypted, openRouterKeyHint = hint)
            }
            write(s)
        }
        return view()
    }

    /** The OpenRouter key: saved in the settings, else from `OPENROUTER_API_KEY`. */
    fun openRouterKey(): String? {
        val s = read()
        if (s.openRouterKeyEncrypted != null) return cipher.decrypt(s.openRouterKeyEncrypted)
        return environmentKey.ifEmpty { null }
    }

    /** Settings for a call; an exception with a message for the user when AI is off or there is no key. */
    fun requireReady(): AiConfig {
        val s = read()
        if (!s.enabled) throw AiNotConfiguredException(AI_OFF)
        val key = openRouterKey() ?: throw AiNotConfiguredException("Brak klucza API OpenRouter. Wpisz go w Ustawieniach → Konfiguracja AI.")
        return AiConfig(key, s.openRouterModel, s.openRouterNoDataCollection)
    }

    /** What the visualisations need: the OpenRouter key and the image model. */
    data class ImageConfig(val apiKey: String, val model: String, val noDataCollection: Boolean)

    /** Settings for an image (the visualisations): AI on and the OpenRouter key. */
    fun requireImageReady(): ImageConfig {
        val ready = requireReady()
        return ImageConfig(ready.apiKey, read().openRouterImageModel, ready.noDataCollection)
    }

    private fun newKey(typed: String): Pair<String?, String?> {
        val trimmed = typed.trim()
        if (trimmed.isEmpty()) return null to null
        if (trimmed.length < 20 || trimmed.any { it.isWhitespace() }) throw AiRequestException("To nie wygląda na klucz API OpenRouter (zwykle zaczyna się od sk-or-).")
        return cipher.encrypt(trimmed) to hint(trimmed)
    }

    private fun keyView(encrypted: String?, savedHint: String?) = when {
        encrypted != null -> KeyView(true, savedHint, KeySource.SETTINGS)
        environmentKey.isNotEmpty() -> KeyView(true, hint(environmentKey), KeySource.ENVIRONMENT)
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
        const val AI_OFF = "Funkcje AI są wyłączone. Włącz je w Ustawieniach → Konfiguracja AI."
        const val OPENROUTER_DEFAULT_MODEL = "anthropic/claude-sonnet-5.5"
        /** Nano Banana 2: realistic, 14 reference images, a moderate price per image. */
        const val OPENROUTER_DEFAULT_IMAGE_MODEL = "google/gemini-3.1-flash-image"
        /** `company/model`, a variant after a colon (`:free`). */
        val OPENROUTER_MODEL_ID = Regex("^[a-z0-9][a-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._~-]{0,127}(:[a-z0-9-]{1,32})?$")

        /** sk-or-v1-abc…xyz9 → "sk-or-…xyz9": enough to recognise the key, reveals nothing. */
        fun hint(key: String) = if (key.length < 12) "…" else key.take(7).let { if (it.startsWith("sk-or-v")) "sk-or-" else it } + "…" + key.takeLast(4)
    }
}
