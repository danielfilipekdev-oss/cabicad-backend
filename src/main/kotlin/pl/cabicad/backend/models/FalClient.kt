package pl.cabicad.backend.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * fal.ai over HTTP (no SDK): the catalog of models (`GET {api}/v1/models` – with the OpenAPI schema of each model),
 * their prices (`GET {api}/v1/models/pricing`), the upload of a file to fal's CDN (`POST {rest}/storage/upload/initiate`
 * then `PUT` to the address it gives), the queue (`POST {queue}/<endpoint id>` → the status / response / cancel URLs it
 * gives, used as given) and downloading a result. The key goes as `Authorization: Key …`. The files sent and made are
 * kept by fal only shortly (`X-Fal-Object-Lifecycle…` – an hour / a day). The base URLs can point to a mock server.
 */
@Component
class FalClient(
    private val mapper: ObjectMapper,
    @Value("\${cabicad.models.fal.api-url:https://api.fal.ai}") private val apiUrl: String,
    @Value("\${cabicad.models.fal.queue-url:https://queue.fal.run}") private val queueUrl: String,
    @Value("\${cabicad.models.fal.rest-url:https://rest.fal.ai}") private val restUrl: String,
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build()

    data class Submitted(val requestId: String, val statusUrl: String, val responseUrl: String, val cancelUrl: String?)

    private fun request(url: String, key: String?): HttpRequest.Builder =
        HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).header("Accept", "application/json").also { b -> key?.let { b.header("Authorization", "Key $it") } }

    private fun send(req: HttpRequest, what: String): HttpResponse<String> {
        val res = runCatching { http.send(req, HttpResponse.BodyHandlers.ofString()) }.getOrElse {
            throw ModelApiException(0, "Brak połączenia z fal.ai ($what): ${it.message ?: it.javaClass.simpleName}.")
        }
        if (res.statusCode() in 200..299 || res.statusCode() == 202) return res
        val detail = runCatching { mapper.readTree(res.body()) }.getOrNull()?.let { j ->
            listOf(j.path("detail"), j.path("error").path("message"), j.path("message"), j.path("error")).firstOrNull { it.isTextual }?.asText()
                ?: j.path("detail").takeIf { it.isArray }?.joinToString("; ") { d -> d.path("msg").asText(d.toString()) }
        } ?: res.body().take(300)
        throw ModelApiException(res.statusCode(), when (res.statusCode()) {
            401, 403 -> "fal.ai odrzuciło klucz API (HTTP ${res.statusCode()}). Sprawdź klucz w Ustawieniach AI."
            402 -> "Na koncie fal.ai brakuje środków (HTTP 402). Doładuj konto na fal.ai."
            404 -> "fal.ai nie zna: $what (HTTP 404)."
            422 -> "fal.ai nie przyjęło zlecenia ($what): $detail"
            429 -> "fal.ai: za dużo zapytań naraz (HTTP 429) – spróbuj za chwilę."
            else -> "fal.ai ($what) odpowiedziało błędem HTTP ${res.statusCode()}: $detail"
        })
    }

    private fun json(res: HttpResponse<String>): JsonNode = runCatching { mapper.readTree(res.body()) }.getOrElse { throw ModelApiException(502, "fal.ai odpowiedziało czymś, co nie jest JSON.") }

    /**
     * One page of the catalog: models of a category with their OpenAPI schemas. fal allows only a few models a page with
     * the schemas (10 in 2026-12) – a refusal naming its maximum is asked again with it.
     */
    fun models(key: String?, category: String, cursor: String?, limit: Int = PAGE): JsonNode {
        val q = buildString {
            append("category=").append(enc(category)).append("&status=active&expand=openapi-3.0&limit=").append(limit)
            cursor?.let { append("&cursor=").append(enc(it)) }
        }
        return try {
            json(send(request("$apiUrl/v1/models?$q", key).GET().build(), "katalog modeli"))
        } catch (e: ModelApiException) {
            val max = Regex("""maximum of (\d+)""").find(e.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
            if (e.status == 400 && max != null && max in 1 until limit) models(key, category, cursor, max) else throw e
        }
    }

    fun modelsById(key: String?, ids: List<String>): JsonNode {
        val q = ids.joinToString("&") { "endpoint_id=" + enc(it) } + "&expand=openapi-3.0"
        return json(send(request("$apiUrl/v1/models?$q", key).GET().build(), "katalog modeli"))
    }

    /** Prices of up to 50 endpoints (needs a key). */
    fun prices(key: String, ids: List<String>): JsonNode {
        val q = ids.joinToString("&") { "endpoint_id=" + enc(it) }
        return json(send(request("$apiUrl/v1/models/pricing?$q", key).GET().build(), "cennik"))
    }

    /** A file on fal's CDN (kept an hour) → its URL for a model's input. */
    fun upload(key: String, bytes: ByteArray, contentType: String, name: String): String {
        val init = json(send(
            request("$restUrl/storage/upload/initiate?storage_type=fal-cdn-v3", key)
                .header("Content-Type", "application/json")
                .header("X-Fal-Object-Lifecycle", """{"expiration_duration_seconds":3600}""")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(mapOf("content_type" to contentType, "file_name" to name))))
                .build(),
            "wysłanie pliku",
        ))
        val uploadUrl = init.path("upload_url").asText("").ifEmpty { throw ModelApiException(502, "fal.ai nie podało adresu do wysłania pliku.") }
        val fileUrl = init.path("file_url").asText("").ifEmpty { throw ModelApiException(502, "fal.ai nie podało adresu pliku.") }
        send(HttpRequest.newBuilder(URI.create(uploadUrl)).timeout(Duration.ofSeconds(120)).header("Content-Type", contentType).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), "wysłanie pliku")
        return fileUrl
    }

    fun submit(key: String, endpointId: String, input: Map<String, Any?>): Submitted {
        val res = json(send(
            request("$queueUrl/$endpointId", key)
                .header("Content-Type", "application/json")
                .header("X-Fal-Object-Lifecycle-Preference", """{"expiration_duration_seconds":86400}""")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(input)))
                .build(),
            "model $endpointId",
        ))
        val id = res.path("request_id").asText("").ifEmpty { throw ModelApiException(502, "fal.ai nie przyjęło zlecenia (brak request_id).") }
        return Submitted(id, res.path("status_url").asText(), res.path("response_url").asText(), res.path("cancel_url").asText("").ifEmpty { null })
    }

    fun status(key: String, url: String): JsonNode = json(send(request("$url${if (url.contains('?')) "&" else "?"}logs=1", key).GET().build(), "stan zlecenia"))

    /** The result of a completed request; an error of the model comes as an exception with its message. */
    fun result(key: String, url: String): JsonNode = json(send(request(url, key).GET().build(), "wynik zlecenia"))

    fun cancel(key: String, url: String) {
        runCatching { send(request(url, key).PUT(HttpRequest.BodyPublishers.noBody()).build(), "przerwanie") }
    }

    /** A file made by a model (its CDN URL – public). */
    fun download(url: String, max: Int): ByteArray {
        val res = runCatching {
            http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(180)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
        }.getOrElse { throw ModelApiException(0, "Nie udało się pobrać wygenerowanego modelu: ${it.message}") }
        if (res.statusCode() !in 200..299) throw ModelApiException(res.statusCode(), "Nie udało się pobrać wygenerowanego modelu (HTTP ${res.statusCode()}).")
        val bytes = res.body().use { it.readNBytes(max + 1) }
        if (bytes.size > max) throw ModelRequestException("Wygenerowany model jest za duży (ponad ${max / (1024 * 1024)} MB).")
        return bytes
    }

    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)

    companion object {
        /** Models a page of the catalog with their schemas – fal's maximum for such a query. */
        const val PAGE = 10
    }
}
