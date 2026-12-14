package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiSettingsServiceTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())

    private fun service(dir: Path, env: String = "") = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), env)

    @Test
    fun `the OpenRouter key saved encrypted, only a hint shown, required for calls, the model and the image model`(@TempDir dir: Path) {
        val s = service(dir)
        assertFalse(s.view().openRouterKey.configured)
        assertEquals(AiSettingsService.OPENROUTER_DEFAULT_MODEL, s.view().openRouterModel)
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        val key = "sk-or-v1-abcdefghijklmnopqrstuvwxyz-9876"
        val view = s.update(true, "openai/gpt-6.2-sol", key, false, "openai/gpt-image-2")
        assertTrue(view.openRouterKey.configured)
        assertEquals("sk-or-…9876", view.openRouterKey.hint)
        assertEquals(AiSettingsService.KeySource.SETTINGS, view.openRouterKey.source)
        assertEquals("openai/gpt-6.2-sol", view.openRouterModel)
        assertFalse(view.openRouterNoDataCollection)
        val file = Files.readString(dir.resolve("ai-settings.json"))
        assertFalse(file.contains("abcdefghijklmnop"), "the key is not stored in plain text")
        assertEquals(AiSettingsService.AiConfig(key, "openai/gpt-6.2-sol", false), service(dir).requireReady())
        assertEquals(AiSettingsService.ImageConfig(key, "openai/gpt-image-2", false), s.requireImageReady())
        // null keeps the key and the models, "" removes the key
        s.update(false)
        assertEquals(key, s.openRouterKey())
        assertEquals("openai/gpt-6.2-sol", s.view().openRouterModel)
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        assertThrows<AiNotConfiguredException> { s.requireImageReady() }
        s.update(true, openRouterApiKey = "")
        assertNull(s.openRouterKey())
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        assertThrows<AiRequestException> { s.update(true, "not a model id") }
        assertThrows<AiRequestException> { s.update(true, openRouterImageModel = "not a model") }
        assertThrows<AiRequestException> { s.update(true, openRouterApiKey = "not a key") }
    }

    @Test
    fun `the key from the environment`(@TempDir dir: Path) {
        val s = service(dir, "sk-or-v1-from-environment-5555")
        assertEquals(AiSettingsService.KeySource.ENVIRONMENT, s.view().openRouterKey.source)
        assertEquals("sk-or-…5555", s.view().openRouterKey.hint)
        s.update(true)
        assertEquals("sk-or-v1-from-environment-5555", s.requireReady().apiKey)
    }

    @Test
    fun `a file of an older version (the Claude API directly) - read, its OpenRouter settings kept, the rest gone with the next save`(@TempDir dir: Path) {
        val cipher = SecretCipher(dir.toString(), "")
        Files.writeString(
            dir.resolve("ai-settings.json"),
            """{"enabled":true,"provider":"anthropic","model":"claude-opus-5-5","apiKeyEncrypted":"${cipher.encrypt("sk-ant-api03-old-key-0123456789")}","apiKeyHint":"sk-ant-…6789",
               "openRouterModel":"google/gemini-4-neon","openRouterKeyEncrypted":"${cipher.encrypt("sk-or-v1-kept-key-0123456789")}","openRouterKeyHint":"sk-or-…6789",
               "openRouterNoDataCollection":true,"openRouterImageModel":"openai/gpt-image-2"}""",
        )
        val s = service(dir)
        assertEquals(AiSettingsService.AiConfig("sk-or-v1-kept-key-0123456789", "google/gemini-4-neon", true), s.requireReady())
        assertEquals("openai/gpt-image-2", s.view().openRouterImageModel)
        s.update(true)
        val saved = Files.readString(dir.resolve("ai-settings.json"))
        assertFalse(saved.contains("apiKeyEncrypted") || saved.contains("claude-opus") || saved.contains("provider"), saved)
        assertTrue(saved.contains("openRouterKeyEncrypted"))
    }
}
