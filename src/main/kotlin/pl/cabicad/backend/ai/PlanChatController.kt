package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** The plan assistant of the room dialog (the conversation is kept by the frontend, with the room). */
@RestController
@RequestMapping("/api/ai")
class PlanChatController(private val service: AssistantChatService) {

    /** One answer of the assistant to the conversation (its last turn is the user's new message). */
    @PostMapping("/plan-chat")
    fun chat(@RequestBody request: PlanChatRequest) = service.chat(PlanChatPrompts.PROFILE, request)

    /** Screening of an attached file for prompt injection (before it is used in a conversation). */
    @PostMapping("/screen")
    fun screen(@RequestBody attachment: ChatAttachment) = service.screen(attachment)
}
