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

/** One HTTP exchange with OpenRouter (replaceable in tests). `apiKey` null: a public endpoint (the list of models). */
fun interface OpenRouterTransport {
    data class Response(val status: Int, val body: String, val retryAfter: String?)

    fun send(method: String, path: String, apiKey: String?, json: String?, headers: Map<String, String>): Response
}

/** [OpenRouterTransport] with the JDK HTTP client. */
@Component
class JdkOpenRouterTransport(private val properties: AiProperties) : OpenRouterTransport {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()

    override fun send(method: String, path: String, apiKey: String?, json: String?, headers: Map<String, String>): OpenRouterTransport.Response {
        val builder = HttpRequest.newBuilder(URI.create(properties.openrouter.baseUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(properties.timeoutSeconds))
            .header("accept", "application/json")
            .header("X-Title", properties.openrouter.appTitle)
        if (apiKey != null) builder.header("Authorization", "Bearer $apiKey")
        headers.forEach { (name, value) -> builder.header(name, value) }
        val request = if (json != null) {
            builder.header("content-type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json)).build()
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
        }
        return try {
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            OpenRouterTransport.Response(response.statusCode(), response.body(), response.headers().firstValue("retry-after").orElse(null))
        } catch (e: HttpTimeoutException) {
            throw AiApiException(0, "OpenRouter nie odpowiedział w ciągu ${properties.timeoutSeconds} s. Spróbuj ponownie albo podziel prośbę na mniejsze kroki.")
        } catch (e: IOException) {
            throw AiApiException(0, "Brak połączenia z OpenRouter (${e.message ?: e.javaClass.simpleName}). Sprawdź internet.")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AiApiException(0, "Przerwano połączenie z OpenRouter.")
        }
    }
}

/**
 * A minimal client of OpenRouter: the Anthropic Messages format (`POST /v1/messages` – the Claude models), the Chat
 * Completions format (`POST /v1/chat/completions` – the other models), the Image API (`POST /v1/images`, the image
 * models and their endpoints), the key (`GET /v1/key`) and the list of models (`GET /v1/models`, public). Retries on limits / overload (429, 5xx – honouring `retry-after`) and turns
 * errors into messages in Polish.
 */
@Component
class OpenRouterClient(private val transport: OpenRouterTransport, private val mapper: ObjectMapper) {
    private val log = LoggerFactory.getLogger(OpenRouterClient::class.java)

    /** POST /v1/messages (the Anthropic format); `betas` go to `anthropic-beta`. Returns the raw response. */
    fun messages(apiKey: String, body: Map<String, Any?>, betas: List<String> = emptyList()): JsonNode =
        post("/v1/messages", apiKey, body, if (betas.isEmpty()) emptyMap() else mapOf("anthropic-beta" to betas.joinToString(",")))

    /** POST /v1/chat/completions (the OpenAI format). Returns the raw response (an error inside a 200 is thrown). */
    fun chatCompletions(apiKey: String, body: Map<String, Any?>): JsonNode {
        val tree = post("/v1/chat/completions", apiKey, body, emptyMap())
        val error = tree.path("error")
        if (error.isObject) throw AiApiException(error.path("code").asInt(502), "OpenRouter zwrócił błąd: ${error.path("message").asText("nieznany")}")
        return tree
    }

    /** GET /v1/key: the key's label, limit and usage – also the check of a key (free). */
    fun keyInfo(apiKey: String): JsonNode {
        val response = transport.send("GET", "/v1/key", apiKey, null, emptyMap())
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body).path("data")
    }

    /** POST /v1/images – OpenRouter's Image API (the visualisations). Returns the raw response (`data[].b64_json`, `usage`). */
    fun images(apiKey: String, body: Map<String, Any?>): JsonNode = post("/v1/images", apiKey, body, emptyMap())

    /** GET /v1/images/models – the image models with what they take (`supported_parameters`). */
    fun imageModels(apiKey: String?): JsonNode = get("/v1/images/models", apiKey)

    /** GET /v1/images/models/{id}/endpoints – the providers of an image model with their prices. */
    fun imageModelEndpoints(apiKey: String?, id: String): JsonNode = get("/v1/images/models/$id/endpoints", apiKey)

    private fun get(path: String, apiKey: String?): JsonNode {
        val response = transport.send("GET", path, apiKey, null, emptyMap())
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body)
    }

    /** GET /v1/models with the given query (public – no key). */
    fun models(query: String): JsonNode {
        val response = transport.send("GET", "/v1/models$query", null, null, emptyMap())
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body)
    }

    private fun post(path: String, apiKey: String, body: Map<String, Any?>, headers: Map<String, String>): JsonNode {
        val json = mapper.writeValueAsString(body)
        var response = transport.send("POST", path, apiKey, json, headers)
        var attempt = 1
        while (response.status in RETRYABLE && attempt < MAX_ATTEMPTS) {
            val wait = retryDelayMs(response, attempt)
            log.info("OpenRouter zwrócił {} – ponawiam za {} ms (próba {}/{})", response.status, wait, attempt + 1, MAX_ATTEMPTS)
            sleep(wait)
            attempt++
            response = transport.send("POST", path, apiKey, json, headers)
        }
        if (response.status / 100 != 2) throw toException(response)
        return mapper.readTree(response.body)
    }

    private fun toException(response: OpenRouterTransport.Response): AiApiException {
        val error = runCatching { mapper.readTree(response.body).path("error") }.getOrNull()
        val apiMessage = error?.path("message")?.asText(null)
        // the provider's own message (the model's company) – OpenRouter puts it into metadata.raw
        val raw = error?.path("metadata")?.path("raw")?.let { if (it.isTextual) it.asText() else if (it.isMissingNode || it.isNull) null else it.toString() }
        val detail = listOfNotNull(apiMessage?.takeIf { it.isNotBlank() }, raw?.takeIf { it.isNotBlank() }?.take(300)).joinToString(" – ").let { if (it.isEmpty()) "" else " Szczegóły: $it" }
        val message = when (response.status) {
            400 -> "OpenRouter odrzucił zapytanie (400).$detail"
            401 -> "Nieprawidłowy klucz API OpenRouter (401). Sprawdź klucz w Ustawieniach AI."
            402 -> "Brak środków na koncie OpenRouter (402). Doładuj konto albo wybierz darmowy model.$detail"
            403 -> "OpenRouter odmówił (403) – np. moderacja treści albo ograniczenia klucza.$detail"
            404 -> "Nie znaleziono modelu albo dostawcy spełniającego ustawienia (404).$detail"
            408 -> "Przekroczono czas zapytania w OpenRouter (408). Spróbuj ponownie."
            413 -> "Pliki są za duże dla modelu (413). Dołącz mniejsze pliki albo mniej stron."
            429 -> "Przekroczono limit zapytań (429) – przy darmowych modelach limity są niskie. Spróbuj za chwilę.$detail"
            502 -> "Dostawca modelu nie odpowiedział poprawnie (502). Spróbuj ponownie albo wybierz inny model.$detail"
            503 -> "Żaden dostawca modelu nie jest teraz dostępny (503). Spróbuj później albo wybierz inny model.$detail"
            else -> "Błąd OpenRouter (${response.status}).$detail"
        }
        return AiApiException(response.status, message)
    }

    private fun retryDelayMs(response: OpenRouterTransport.Response, attempt: Int): Long =
        response.retryAfter?.trim()?.toLongOrNull()?.let { minOf(60_000, it * 1000) } ?: if (attempt == 1) 2_000 else 8_000

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AiApiException(0, "Przerwano oczekiwanie na OpenRouter.")
        }
    }

    companion object {
        val RETRYABLE = setOf(429, 500, 502, 503, 504, 529)
        const val MAX_ATTEMPTS = 3
    }
}
