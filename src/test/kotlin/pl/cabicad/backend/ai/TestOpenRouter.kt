package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * A fake OpenRouter for the tests of the assistants: the list of models is empty (no limits, no prices – the
 * configured screening model), every other call is answered by [answer] (status, body); records what was sent.
 */
class FakeOpenRouter(private val answer: (path: String, json: String?) -> Pair<Int, String>) : OpenRouterTransport {
    /** The bodies of the calls (not the list of models), in order. */
    val requests = mutableListOf<String>()
    /** The paths of the calls (not the list of models). */
    val paths = mutableListOf<String>()
    /** The extra headers of the calls (`anthropic-beta`). */
    val headers = mutableListOf<Map<String, String>>()
    val keys = mutableListOf<String?>()

    override fun send(method: String, path: String, apiKey: String?, json: String?, headers: Map<String, String>): OpenRouterTransport.Response {
        if (method == "GET" && path.startsWith("/v1/models")) return OpenRouterTransport.Response(200, """{"data":[]}""", null)
        requests += json ?: ""
        paths += path
        this.headers += headers
        keys += apiKey
        val (status, body) = answer(path, json)
        return OpenRouterTransport.Response(status, body, null)
    }

    companion object {
        /** Answers with the queued bodies (status 200). */
        fun queue(answers: ArrayDeque<String>) = FakeOpenRouter { _, _ -> 200 to answers.removeFirst() }

        /** Answers with the queued statuses and bodies. */
        fun queued(answers: ArrayDeque<Pair<Int, String>>) = FakeOpenRouter { _, _ -> answers.removeFirst() }
    }
}

/** The AI settings and the assistants of the tests: AI on, an OpenRouter key and a Claude model (OpenRouter's Anthropic format). */
object TestAi {
    const val MODEL = "anthropic/claude-sonnet-5.5"
    const val KEY = "sk-or-v1-test-key-0123456789abcd"

    fun settings(dir: Path, mapper: ObjectMapper, model: String = MODEL, environmentKey: String = ""): AiSettingsService =
        AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), environmentKey).also { it.update(true, model, KEY) }

    fun service(
        dir: Path,
        mapper: ObjectMapper,
        transport: OpenRouterTransport,
        contexts: AiContextService = AiContextService(mapper, dir.toString()),
        settings: AiSettingsService = settings(dir, mapper),
    ): AssistantChatService {
        val client = OpenRouterClient(transport, mapper)
        return AssistantChatService(settings, mapper, contexts, ModelConnections(client, OpenRouterModels(client, AiProperties()), mapper))
    }
}
