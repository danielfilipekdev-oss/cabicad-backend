package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.Base64

/**
 * The base context of the assistants (`plan`, `furniture`, `room`): text and reference files put at the start of every
 * conversation – and of the visualisations (`render`): put into every image's request. A new file is screened for
 * prompt injection (a suspected one stays off until the user switches it on) and – for an assistant – its tokens are
 * counted. Only from this computer, like the other AI endpoints (`AiConfig`).
 */
@RestController
@RequestMapping("/api/settings/ai/context")
class AiContextController(private val contexts: AiContextService, private val chat: AssistantChatService) {

    data class TextRequest(val text: String = "")
    data class FileRequest(val name: String = "", val mediaType: String = "", val data: String = "")
    data class EnabledRequest(val enabled: Boolean = true)

    @GetMapping
    fun get() = contexts.view()

    @PutMapping("/{assistant}")
    fun setText(@PathVariable assistant: String, @RequestBody request: TextRequest) = contexts.setText(assistant, request.text)

    @PostMapping("/{assistant}/files")
    fun addFile(@PathVariable assistant: String, @RequestBody request: FileRequest): ContextFile {
        val bytes = runCatching { Base64.getDecoder().decode(request.data) }.getOrElse { throw AiRequestException("Zły format pliku.") }
        contexts.checkNewFile(assistant, request.name, request.mediaType, bytes)
        if (assistant == AiContextService.RENDER) {
            // an image model: no tokens to count; screened also when only the visualisations are set up
            return contexts.addFile(assistant, request.name, request.mediaType, bytes, chat.screenRenderContextFile(request.name, request.mediaType, bytes), null)
        }
        val screening = chat.screenContextFile(request.name, request.mediaType, bytes)
        val tokens = chat.countContextTokens(request.name, request.mediaType, bytes)
        return contexts.addFile(assistant, request.name, request.mediaType, bytes, screening, tokens)
    }

    @PutMapping("/{assistant}/files/{id}")
    fun setEnabled(@PathVariable assistant: String, @PathVariable id: String, @RequestBody request: EnabledRequest) = contexts.setEnabled(assistant, id, request.enabled)

    @DeleteMapping("/{assistant}/files/{id}")
    fun removeFile(@PathVariable assistant: String, @PathVariable id: String) = contexts.removeFile(assistant, id)
}
