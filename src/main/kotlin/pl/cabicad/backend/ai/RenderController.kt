package pl.cabicad.backend.ai

import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * `POST /api/ai/render` – a realistic visualisation of the room from a screenshot of its 3D view and the context
 * ([RenderService]); only from this computer, like every AI endpoint (`AiConfig`).
 */
@RestController
@RequestMapping("/api/ai")
class RenderController(private val service: RenderService) {
    @PostMapping("/render")
    fun render(@RequestBody request: RenderService.RenderRequest) = service.render(request)
}
