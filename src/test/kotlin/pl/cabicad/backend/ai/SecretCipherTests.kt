package pl.cabicad.backend.ai

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SecretCipherTests {
    @Test
    fun `encrypts, decrypts, the key file is created on first use only`(@TempDir dir: Path) {
        val cipher = SecretCipher(dir.toString(), "")
        assertFalse(Files.exists(dir.resolve("secret.key")))
        val a = cipher.encrypt("sk-ant-api03-secret")
        val b = cipher.encrypt("sk-ant-api03-secret")
        assertNotEquals(a, b, "a new IV each time")
        assertTrue(a.startsWith("v1:"))
        assertTrue(Files.exists(dir.resolve("secret.key")))
        // the same key file → the same key
        assertEquals("sk-ant-api03-secret", SecretCipher(dir.toString(), "").decrypt(a))
    }
}
