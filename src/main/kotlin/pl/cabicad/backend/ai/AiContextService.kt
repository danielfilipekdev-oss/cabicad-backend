package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID

/** One file of an assistant's base context – its bytes in `<data-dir>/ai-context/<id>`. */
data class ContextFile(
    val id: String,
    val name: String,
    val mediaType: String,
    val size: Long,
    /** Tokens of the file in a request (the free count_tokens endpoint), null when it could not be counted. */
    val tokens: Int? = null,
    /** The injection screening at upload (a fast model). */
    val suspected: Boolean = false,
    val reason: String = "",
    /** Sent in the conversations: a file that passed the screening at once, a suspected one after the user's decision. */
    val enabled: Boolean = true,
    val addedAt: Instant? = null,
)

/** The base context of one assistant (or of the visualisations): the user's standing guidance (text) and reference files. */
data class AssistantContext(val text: String = "", val files: List<ContextFile> = emptyList())

/** What is kept in `<data-dir>/ai-context.json`. */
data class StoredAiContext(
    val plan: AssistantContext = AssistantContext(),
    val furniture: AssistantContext = AssistantContext(),
    val room: AssistantContext = AssistantContext(),
    /** The visualisations ("✦ Renderuj"): the text and text files go into the image model's prompt, images as reference images. */
    val render: AssistantContext = AssistantContext(),
)

/**
 * The base context of the assistants (Ustawienia AI → Kontekst bazowy): text and files the user adds once – e.g.
 * carpentry practices, their standards – put at the start of every conversation with that assistant
 * (`AssistantChatService.buildMessages`) – and the visualisations' own (`render`, used by `RenderService` in every
 * image: no PDF – the image models do not read it). One user, one installation: a small JSON file and the files beside it.
 */
@Service
class AiContextService(private val mapper: ObjectMapper, @Value("\${cabicad.data-dir:./data}") dataDir: String) {
    private val root: Path = Path.of(dataDir).toAbsolutePath().normalize()
    private val file: Path = root.resolve("ai-context.json")
    private val filesDir: Path = root.resolve("ai-context")
    private val lock = Any()

    data class Limits(val text: Int = MAX_TEXT, val files: Int = MAX_FILES, val fileBytes: Long = MAX_FILE_BYTES, val totalBytes: Long = MAX_TOTAL_BYTES, val mediaTypes: Set<String> = MEDIA_TYPES)

    data class View(val plan: AssistantContext, val furniture: AssistantContext, val room: AssistantContext, val render: AssistantContext, val limits: Limits = Limits())

    fun view(): View = read().let { View(it.plan, it.furniture, it.room, it.render) }

    fun get(assistant: String): AssistantContext = of(read(), checked(assistant))

    fun setText(assistant: String, text: String): AssistantContext {
        val a = checked(assistant)
        val t = text.replace("\r\n", "\n").trim()
        if (t.length > MAX_TEXT) throw AiRequestException("Kontekst bazowy jest za długi (najwyżej $MAX_TEXT znaków).")
        return update(a) { it.copy(text = t) }
    }

    /** Checks a new file against the limits before it is screened (the screening costs a call). */
    fun checkNewFile(assistant: String, name: String, mediaType: String, bytes: ByteArray) {
        val ctx = get(assistant)
        if (name.isBlank() || name.length > 200) throw AiRequestException("Zła nazwa pliku.")
        if (mediaType !in MEDIA_TYPES) throw AiRequestException("Nieobsługiwany rodzaj pliku: PDF, PNG, JPG, WEBP, TXT albo MD.")
        if (assistant == RENDER && mediaType == "application/pdf") throw AiRequestException("Modele obrazu nie czytają PDF – do wizualizacji dodaj obraz (PNG, JPG, WEBP) albo tekst (TXT, MD).")
        if (bytes.isEmpty()) throw AiRequestException("Pusty plik.")
        if (bytes.size > MAX_FILE_BYTES) throw AiRequestException("Plik jest za duży (najwyżej ${MAX_FILE_BYTES / 1_000_000} MB).")
        if (ctx.files.size >= MAX_FILES) throw AiRequestException("Najwyżej $MAX_FILES pliki w kontekście bazowym ${if (assistant == RENDER) "wizualizacji" else "jednego asystenta"}.")
        if (ctx.files.sumOf { it.size } + bytes.size > MAX_TOTAL_BYTES) throw AiRequestException("Pliki kontekstu bazowego byłyby za duże (razem najwyżej ${MAX_TOTAL_BYTES / 1_000_000} MB).")
        if (isText(mediaType)) {
            val text = runCatching { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
                ?: throw AiRequestException("Plik tekstowy musi być w UTF-8.")
            val max = if (assistant == RENDER) MAX_RENDER_TEXT_FILE else MAX_TEXT_FILE
            if (text.length > max) throw AiRequestException("Plik tekstowy jest za długi (najwyżej $max znaków${if (assistant == RENDER) " – trafia do polecenia dla modelu obrazu" else ""}).")
        }
    }

    fun addFile(assistant: String, name: String, mediaType: String, bytes: ByteArray, screening: ScreenResult, tokens: Int?): ContextFile {
        val a = checked(assistant)
        checkNewFile(a, name, mediaType, bytes)
        val f = ContextFile(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            mediaType = mediaType,
            size = bytes.size.toLong(),
            tokens = tokens,
            suspected = screening.suspected,
            reason = screening.reason,
            enabled = !screening.suspected,
            addedAt = Instant.now(),
        )
        synchronized(lock) {
            Files.createDirectories(filesDir)
            Files.write(filesDir.resolve(f.id), bytes)
            update(a) { it.copy(files = it.files + f) }
        }
        return f
    }

    fun setEnabled(assistant: String, id: String, enabled: Boolean): AssistantContext {
        val a = checked(assistant)
        if (get(a).files.none { it.id == id }) throw AiRequestException("Nie ma takiego pliku.")
        return update(a) { c -> c.copy(files = c.files.map { if (it.id == id) it.copy(enabled = enabled) else it }) }
    }

    fun removeFile(assistant: String, id: String): AssistantContext {
        val a = checked(assistant)
        if (get(a).files.none { it.id == id }) throw AiRequestException("Nie ma takiego pliku.")
        synchronized(lock) {
            val next = update(a) { c -> c.copy(files = c.files.filter { it.id != id }) }
            Files.deleteIfExists(filesDir.resolve(id))
            return next
        }
    }

    /** The bytes of a file (null when it is missing on the disk). */
    fun bytes(id: String): ByteArray? {
        if (!ID.matches(id)) return null
        val p = filesDir.resolve(id)
        return if (Files.exists(p)) Files.readAllBytes(p) else null
    }

    private fun checked(assistant: String): String {
        if (assistant !in ASSISTANTS) throw AiRequestException("Nieznany asystent: $assistant")
        return assistant
    }

    private fun of(s: StoredAiContext, assistant: String) = when (assistant) {
        "plan" -> s.plan
        "room" -> s.room
        RENDER -> s.render
        else -> s.furniture
    }

    private fun update(assistant: String, change: (AssistantContext) -> AssistantContext): AssistantContext = synchronized(lock) {
        val s = read()
        val next = change(of(s, assistant))
        write(
            when (assistant) {
                "plan" -> s.copy(plan = next)
                "room" -> s.copy(room = next)
                RENDER -> s.copy(render = next)
                else -> s.copy(furniture = next)
            },
        )
        next
    }

    private fun read(): StoredAiContext = synchronized(lock) {
        if (!Files.exists(file)) return StoredAiContext()
        return try {
            mapper.readValue<StoredAiContext>(file.toFile())
        } catch (e: Exception) {
            StoredAiContext()
        }
    }

    private fun write(s: StoredAiContext) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("ai-context.json.tmp")
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), s)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        /** The visualisations' base context (not a chat profile). */
        const val RENDER = "render"

        /** The ids of the profiles (`AssistantProfile.id`) and of the visualisations. */
        val ASSISTANTS = setOf("plan", "furniture", "room", RENDER)
        const val MAX_TEXT = 20_000
        const val MAX_TEXT_FILE = 200_000
        /** A text file of the visualisations goes into the image model's prompt (the models take a few tens of thousands of characters). */
        const val MAX_RENDER_TEXT_FILE = 20_000
        const val MAX_FILES = 5
        const val MAX_FILE_BYTES = 5_000_000L
        /** Counted with the conversation's own files toward the limit of a request. */
        const val MAX_TOTAL_BYTES = 8_000_000L
        val MEDIA_TYPES = setOf("application/pdf", "image/png", "image/jpeg", "image/webp", "text/plain", "text/markdown")
        private val ID = Regex("^[0-9a-f-]{36}$")

        fun isText(mediaType: String) = mediaType.startsWith("text/")
    }
}
