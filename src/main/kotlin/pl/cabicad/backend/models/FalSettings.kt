package pl.cabicad.backend.models

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import pl.cabicad.backend.ai.SecretCipher
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The settings of the 3D models' generation (Ustawienia AI → "Modele 3D (fal.ai)"): the fal.ai key (encrypted with the
 * same key as the AI keys – `SecretCipher`; never sent back, only its hint), the model for a description
 * (`text-to-3d`) and for photos (`image-to-3d`), the quality, the price a model may cost without asking and the
 * monthly limit. Kept in `<data-dir>/models/fal-settings.json`; `FAL_KEY` of the environment as a fallback key.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class StoredFalSettings(
    val keyEncrypted: String? = null,
    val keyHint: String? = null,
    val textModel: String = FalSettingsService.DEFAULT_TEXT_MODEL,
    val imageModel: String = FalSettingsService.DEFAULT_IMAGE_MODEL,
    val quality: String = "standard",
    /** USD: a model estimated at most this is generated without asking. */
    val maxPerModel: Double = 0.5,
    /** USD a month (all the generations of the calendar month). */
    val monthlyLimit: Double = 10.0,
)

data class FalSettingsView(
    val configured: Boolean,
    val keyHint: String?,
    val keySource: String,
    val textModel: String,
    val imageModel: String,
    val quality: String,
    val maxPerModel: Double,
    val monthlyLimit: Double,
    val spentThisMonth: Double,
)

data class FalSettingsUpdate(
    val key: String? = null,
    val removeKey: Boolean = false,
    val textModel: String? = null,
    val imageModel: String? = null,
    val quality: String? = null,
    val maxPerModel: Double? = null,
    val monthlyLimit: Double? = null,
)

@Service
class FalSettingsService(
    private val mapper: ObjectMapper,
    private val cipher: SecretCipher,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${FAL_KEY:}") private val keyFromEnvironment: String,
) {
    private val file: Path = Path.of(dataDir).toAbsolutePath().normalize().resolve("models").resolve("fal-settings.json")

    companion object {
        const val DEFAULT_TEXT_MODEL = "tripo3d/h3.1/text-to-3d"
        const val DEFAULT_IMAGE_MODEL = "tripo3d/h3.1/image-to-3d"
        val ENDPOINT_ID = Regex("^[a-z0-9][a-z0-9._-]*(/[a-z0-9][a-z0-9._-]*){1,4}$", RegexOption.IGNORE_CASE)
        val QUALITIES = setOf("fast", "standard", "detailed")
    }

    @Synchronized
    fun read(): StoredFalSettings =
        if (!Files.exists(file)) StoredFalSettings() else runCatching { mapper.readValue<StoredFalSettings>(file.toFile()) }.getOrDefault(StoredFalSettings())

    private fun write(s: StoredFalSettings) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "fal", ".tmp")
        mapper.writeValue(tmp.toFile(), s)
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** The key to call fal with (settings first, then the environment), or null. */
    fun key(): String? = read().keyEncrypted?.let { runCatching { cipher.decrypt(it) }.getOrNull() } ?: keyFromEnvironment.takeIf { it.isNotBlank() }?.trim()

    fun requireKey(): String = key() ?: throw ModelNotConfiguredException("Generowanie modeli 3D idzie przez fal.ai – wpisz klucz API fal w Ustawieniach AI (sekcja „Modele 3D”).")

    fun view(spent: Double): FalSettingsView {
        val s = read()
        return FalSettingsView(
            configured = key() != null,
            keyHint = if (s.keyEncrypted != null) s.keyHint else keyFromEnvironment.takeIf { it.isNotBlank() }?.let(::hint),
            keySource = if (s.keyEncrypted != null) "settings" else if (keyFromEnvironment.isNotBlank()) "environment" else "none",
            textModel = s.textModel,
            imageModel = s.imageModel,
            quality = s.quality,
            maxPerModel = s.maxPerModel,
            monthlyLimit = s.monthlyLimit,
            spentThisMonth = spent,
        )
    }

    @Synchronized
    fun update(u: FalSettingsUpdate) {
        var s = read()
        u.key?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it.length < 16 || it.any(Char::isWhitespace)) throw ModelRequestException("To nie wygląda na klucz API fal.ai.")
            s = s.copy(keyEncrypted = cipher.encrypt(it), keyHint = hint(it))
        }
        if (u.removeKey) s = s.copy(keyEncrypted = null, keyHint = null)
        u.textModel?.let { if (!ENDPOINT_ID.matches(it)) throw ModelRequestException("Zły identyfikator modelu: ${it.take(80)}"); s = s.copy(textModel = it) }
        u.imageModel?.let { if (!ENDPOINT_ID.matches(it)) throw ModelRequestException("Zły identyfikator modelu: ${it.take(80)}"); s = s.copy(imageModel = it) }
        u.quality?.let { if (it !in QUALITIES) throw ModelRequestException("Nieznana jakość: $it"); s = s.copy(quality = it) }
        u.maxPerModel?.let { if (!it.isFinite() || it < 0 || it > 100) throw ModelRequestException("Limit ceny modelu: 0–100 $."); s = s.copy(maxPerModel = it) }
        u.monthlyLimit?.let { if (!it.isFinite() || it < 0 || it > 10000) throw ModelRequestException("Limit miesięczny: 0–10000 $."); s = s.copy(monthlyLimit = it) }
        write(s)
    }

    private fun hint(key: String) = if (key.length <= 8) "…" else "${key.take(4)}…${key.takeLast(4)}"
}

/** No fal key – 409 with a link to the settings (like the AI). */
class ModelNotConfiguredException(message: String) : RuntimeException(message)

/** A generation would cost more than the limits allow without asking – 409 with the estimate (the frontend asks). */
class ModelCostException(val estimate: Double?, val limit: Double, val spent: Double, val monthly: Double, message: String) : RuntimeException(message)

/** fal.ai answered with an error / can't be reached – 502 with the message in Polish. */
class ModelApiException(val status: Int, message: String) : RuntimeException(message)
