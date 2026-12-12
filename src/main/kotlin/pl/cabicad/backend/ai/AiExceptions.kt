package pl.cabicad.backend.ai

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** AI features switched off or no API key – the frontend shows the message with a link to the settings. */
class AiNotConfiguredException(message: String) : RuntimeException(message)

/** An error of a model API (the Claude API, OpenRouter) or of the connection to it, with a message in Polish. */
class AiApiException(val status: Int, message: String) : RuntimeException(message)

/** A request of the frontend that breaks the rules (sizes, types, the order of the turns…). */
class AiRequestException(message: String) : RuntimeException(message)

/** An AI endpoint called from another computer while `cabicad.ai.allow-remote` is off. */
class AiForbiddenException(message: String) : RuntimeException(message)

data class AiError(val message: String, val code: String)

@RestControllerAdvice(basePackages = ["pl.cabicad.backend.ai"])
class AiExceptionHandler {
    @ExceptionHandler(AiNotConfiguredException::class)
    fun notConfigured(e: AiNotConfiguredException) = ResponseEntity.status(HttpStatus.CONFLICT).body(AiError(e.message ?: "", "not-configured"))

    @ExceptionHandler(AiApiException::class)
    fun api(e: AiApiException) = ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(AiError(e.message ?: "", "api-${e.status}"))

    @ExceptionHandler(AiForbiddenException::class)
    fun forbidden(e: AiForbiddenException) = ResponseEntity.status(HttpStatus.FORBIDDEN).body(AiError(e.message ?: "", "forbidden"))

    @ExceptionHandler(AiRequestException::class)
    fun request(e: AiRequestException) = ResponseEntity.badRequest().body(AiError(e.message ?: "", "bad-request"))
}
