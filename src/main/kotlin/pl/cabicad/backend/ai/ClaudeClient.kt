package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/** One HTTP exchange with the Claude API (replaceable in tests). */
fun interface ClaudeTransport {
    data class Response(val status: Int, val body: String, val retryAfter: String?)

    fun send(method: String, path: String, apiKey: String, json: String?): Response

    /** With extra headers (`anthropic-beta`); without them by default. */
    fun send(method: String, path: String, apiKey: String, json: String?, headers: Map<String, String>): Response = send(method, path, apiKey, json)
}

/** [ClaudeTransport] with the JDK HTTP client. */
@Component
class JdkClaudeTransport(private val properties: AiProperties) : ClaudeTransport {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()

    override fun send(method: String, path: String, apiKey: String, json: String?): ClaudeTransport.Response = send(method, path, apiKey, json, emptyMap())

    override fun send(method: String, path: String, apiKey: String, json: String?, headers: Map<String, String>): ClaudeTransport.Response {
        val builder = HttpRequest.newBuilder(URI.create(properties.baseUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(properties.timeoutSeconds))
            .header("x-api-key", apiKey)
            .header("anthropic-version", properties.apiVersion)
            .header("accept", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        val request = if (json != null) {
            builder.header("content-type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json)).build()
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
        }
        return try {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            ClaudeTransport.Response(response.statusCode(), response.body(), response.headers().firstValue("retry-after").orElse(null))
        } catch (e: HttpTimeoutException) {
            throw AiApiException(0, "API Anthropic nie odpowiedziało w ciągu ${properties.timeoutSeconds} s. Spróbuj ponownie albo podziel prośbę na mniejsze kroki.")
        } catch (e: IOException) {
            throw AiApiException(0, "Brak połączenia z API Anthropic (${e.message ?: e.javaClass.simpleName}). Sprawdź internet.")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AiApiException(0, "Przerwano połączenie z API Anthropic.")
        }
    }
}

/**
 * A minimal client of the Messages API (`POST /v1/messages`): retries on overload / limits (429, 5xx, 529 –
 * honouring `retry-after`) and turns errors into messages in Polish (as in KsięgowyAI).
 */
@Component
class ClaudeClient(private val transport: ClaudeTransport, private val mapper: ObjectMapper) {
    private val log = LoggerFactory.getLogger(ClaudeClient::class.java)

    /** POST /v1/messages; the body is built by the caller, `betas` go to `anthropic-beta`. Returns the raw response. */
    fun createMessage(apiKey: String, body: Map<String, Any?>, betas: List<String> = emptyList()): JsonNode {
        val json = mapper.writeValueAsString(body)
        val headers = if (betas.isEmpty()) emptyMap() else mapOf("anthropic-beta" to betas.joinToString(","))
        var response = transport.send("POST", "/v1/messages", apiKey, json, headers)
        var attempt = 1
        while (response.status in RETRYABLE && attempt < MAX_ATTEMPTS) {
            val wait = retryDelayMs(response, attempt)
            log.info("API Anthropic zwróciło {} – ponawiam za {} ms (próba {}/{})", response.status, wait, attempt + 1, MAX_ATTEMPTS)
            sleep(wait)
            attempt++
            response = transport.send("POST", "/v1/messages", apiKey, json, headers)
        }
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body)
    }

    /** POST /v1/messages/count_tokens (free): the input tokens of a request body (model + messages). */
    fun countTokens(apiKey: String, body: Map<String, Any?>): Int {
        val response = transport.send("POST", "/v1/messages/count_tokens", apiKey, mapper.writeValueAsString(body), emptyMap())
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body).path("input_tokens").asInt()
    }

    /** Checks a key at no cost: GET /v1/models. */
    fun verifyKey(apiKey: String) {
        val response = transport.send("GET", "/v1/models?limit=1", apiKey, null)
        if (response.status / 100 != 2) throw toException(response)
    }

    private fun toException(response: ClaudeTransport.Response): AiApiException {
        val apiMessage = runCatching { mapper.readTree(response.body).path("error").path("message").asText(null) }.getOrNull()
        val detail = if (apiMessage.isNullOrBlank()) "" else " Szczegóły: $apiMessage"
        val message = when (response.status) {
            400 -> "API odrzuciło zapytanie (400).$detail"
            401 -> "Nieprawidłowy klucz API Anthropic (401). Sprawdź klucz w Ustawieniach AI."
            403 -> "Klucz API nie ma uprawnień do tej operacji (403).$detail"
            404 -> "Nie znaleziono zasobu lub modelu (404).$detail"
            413 -> "Pliki są za duże dla API (413). Dołącz mniejsze pliki albo mniej stron."
            429 -> "Przekroczono limit zapytań API (429). Spróbuj ponownie za chwilę.$detail"
            529 -> "Serwery API Anthropic są przeciążone (529). Spróbuj ponownie później."
            else -> "Błąd API Anthropic (${response.status}).$detail"
        }
        return AiApiException(response.status, message)
    }

    private fun retryDelayMs(response: ClaudeTransport.Response, attempt: Int): Long =
        response.retryAfter?.trim()?.toLongOrNull()?.let { minOf(60_000, it * 1000) } ?: if (attempt == 1) 2_000 else 8_000

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AiApiException(0, "Przerwano oczekiwanie na API.")
        }
    }

    companion object {
        val RETRYABLE = setOf(429, 500, 502, 503, 504, 529)
        const val MAX_ATTEMPTS = 3
    }
}
