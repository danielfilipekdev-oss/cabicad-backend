package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The furniture assistant of the furniture editor: one answer to the conversation kept by the frontend (with the
 * furniture). The frontend runs the tools the answer calls and sends their results with the next turn.
 */
@RestController
@RequestMapping("/api/ai")
class FurnitureChatController(private val service: AssistantChatService) {

    @PostMapping("/furniture-chat")
    fun chat(@RequestBody request: PlanChatRequest) = service.chat(FurnitureChatPrompts.PROFILE, request)
}
