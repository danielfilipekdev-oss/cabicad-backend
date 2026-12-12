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
    fun `key saved encrypted, only a hint shown, required for calls`(@TempDir dir: Path) {
        val s = service(dir)
        assertFalse(s.view().apiKeyConfigured)
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        val key = "sk-ant-api03-abcdefghijklmnopqrstuvwxyz-1234"
        val view = s.update(true, "claude-opus-5-5", key)
        assertTrue(view.apiKeyConfigured)
        assertEquals("sk-ant-…1234", view.apiKeyHint)
        assertEquals(AiSettingsService.KeySource.SETTINGS, view.apiKeySource)
        val file = Files.readString(dir.resolve("ai-settings.json"))
        assertFalse(file.contains("abcdefghijklmnop"), "the key is not stored in plain text")
        assertEquals(AiSettingsService.AiConfig(key, "claude-opus-5-5"), service(dir).requireReady())
        // null keeps the key, "" removes it
        s.update(false, "claude-sonnet-5-5", null)
        assertEquals(key, s.apiKey())
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        s.update(true, "claude-sonnet-5-5", "")
        assertNull(s.apiKey())
        assertThrows<AiRequestException> { s.update(true, "gpt-5", null) }
        assertThrows<AiRequestException> { s.update(true, "claude-sonnet-5-5", "not a key") }
    }

    @Test
    fun `key from the environment`(@TempDir dir: Path) {
        val s = service(dir, "sk-ant-api03-from-environment-0000")
        assertEquals(AiSettingsService.KeySource.ENVIRONMENT, s.view().apiKeySource)
        assertEquals("sk-ant-…0000", s.view().apiKeyHint)
    }
}
