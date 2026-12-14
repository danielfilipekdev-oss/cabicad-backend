package pl.cabicad.backend.ai

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encryption of secrets (the API keys of OpenRouter and fal.ai) with AES-256-GCM – like in KsięgowyAI. The encryption key comes from
 * `CABICAD_SECRET_KEY` (Base64, 32 bytes) or from `<data-dir>/secret.key`, created on the first start (owner-only
 * permissions where the file system supports them). The settings file alone does not reveal the API key.
 */
@Component
class SecretCipher(
    @Value("\${cabicad.data-dir:./data}") private val dataDir: String,
    @Value("\${CABICAD_SECRET_KEY:}") private val keyFromEnvironment: String,
) {
    private val random = SecureRandom()

    /** Read / created on the first use – starting the application writes nothing. */
    private val key: SecretKey by lazy {
        val bytes = if (keyFromEnvironment.isBlank()) {
            loadOrCreate(Path.of(dataDir).toAbsolutePath().normalize().resolve("secret.key"))
        } else {
            Base64.getDecoder().decode(keyFromEnvironment.trim())
        }
        check(bytes.size == 32) { "Klucz szyfrujący musi mieć 32 bajty (Base64)." }
        SecretKeySpec(bytes, "AES")
    }

    fun encrypt(plain: String): String {
        val iv = ByteArray(IV_LENGTH).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(iv + sealed)
    }

    fun decrypt(encrypted: String): String {
        require(encrypted.startsWith(PREFIX)) { "Nieznany format zaszyfrowanej wartości." }
        val all = Base64.getDecoder().decode(encrypted.removePrefix(PREFIX))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, all, 0, IV_LENGTH))
        return String(cipher.doFinal(all, IV_LENGTH, all.size - IV_LENGTH), StandardCharsets.UTF_8)
    }

    private fun loadOrCreate(file: Path): ByteArray {
        if (Files.exists(file)) return Base64.getDecoder().decode(Files.readString(file).trim())
        Files.createDirectories(file.parent)
        val bytes = ByteArray(32).also(random::nextBytes)
        Files.writeString(file, Base64.getEncoder().encodeToString(bytes), StandardOpenOption.CREATE_NEW)
        runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
        return bytes
    }

    private companion object {
        const val PREFIX = "v1:"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
        const val TAG_BITS = 128
    }
}
