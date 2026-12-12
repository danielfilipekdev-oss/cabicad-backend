package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The room assistant of the room view: one answer to the conversation kept by the frontend (with the room). The
 * frontend runs the tools the answer calls and sends their results with the next turn.
 */
@RestController
@RequestMapping("/api/ai")
class RoomChatController(private val service: AssistantChatService) {

    @PostMapping("/room-chat")
    fun chat(@RequestBody request: PlanChatRequest) = service.chat(RoomChatPrompts.PROFILE, request)
}
