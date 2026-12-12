package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OpenRouterTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
    private val pdf = java.util.Base64.getEncoder().encodeToString("%PDF-1.4 rzut".toByteArray())
    private val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(-119, 80, 78, 71, 1, 2, 3, 4))

    private fun model(id: String, name: String, created: Long, prompt: String = "0.000002", completion: String = "0.00001", inputs: List<String> = listOf("text", "image", "file"), tools: Boolean = true, maxOut: Int = 64000) =
        """{"id":"$id","name":"$name","created":$created,"context_length":1000000,"description":"Opis $name",
           "architecture":{"input_modalities":${mapper.writeValueAsString(inputs)},"output_modalities":["text"]},
           "pricing":{"prompt":"$prompt","completion":"$completion","input_cache_read":"0.0000002","input_cache_write":"0.0000025"},
           "top_provider":{"context_length":1000000,"max_completion_tokens":$maxOut},
           "supported_parameters":${if (tools) """["tools","tool_choice","reasoning"]""" else """["reasoning"]"""}}"""

    /** In OpenRouter's popularity order. */
    private val catalog = """{"data":[
        ${model("anthropic/claude-sonnet-5.5", "Anthropic: Claude Sonnet 5.5", 300)},
        ${model("openai/gpt-6.2-sol", "OpenAI: GPT-6.2 Sol", 400)},
        ${model("google/gemini-4-neon", "Google: Gemini 4 Neon", 390, "0.000003", "0.000015", maxOut = 8000)},
        ${model("text/only-model", "Text: Only", 100, inputs = listOf("text"))},
        ${model("anthropic/claude-opus-5.5", "Anthropic: Claude Opus 5.5", 290, "0.000004", "0.00002")},
        ${model("openai/gpt-6.1-sol", "OpenAI: GPT-6.1 Sol", 200)},
        ${model("openai/gpt-6.2-astra", "OpenAI: GPT-6.2 Astra", 400, "0.000008", "0.00004")},
        ${model("openai/gpt-6.2-astra-pro", "OpenAI: GPT-6.2 Astra Pro", 401, "0.000008", "0.00004")},
        ${model("openai/gpt-6.2-astra:batch", "OpenAI: GPT-6.2 Astra (batch)", 400, "0.000004", "0.00002")},
        ${model("google/gemini-neon-latest", "Google: Gemini Neon Latest", 390)},
        ${model("google/gemini-4-carbon", "Google: Gemini 4 Carbon", 380, "0.000004", "0.00002")},
        ${model("no/tools", "No: Tools", 100, tools = false)},
        ${model("anthropic/claude-sonnet-5", "Anthropic: Claude Sonnet 5", 100)},
        ${model("qwen/qwen4-35b:free", "Qwen: Qwen4 35B (free)", 350, "0", "0")},
        ${model("openrouter/auto", "Auto Router", 1, "-1", "-1")},
        ${model("anthropic/claude-haiku-5", "Anthropic: Claude Haiku 5", 100, "0.0000001", "0.0000005")},
        ${model("stealth/tinsel-alpha", "Tinsel Alpha", 500, "0", "0", inputs = listOf("text", "image", "file", "audio"))}
    ]}"""

    @Test
    fun `models - popularity order kept, only files + images + tools, no batch, aliases or routers, owner, prices, free, the newest recommended`() {
        val models = OpenRouterModels.parse(mapper.readTree(catalog))
        assertEquals(
            listOf(
                "anthropic/claude-sonnet-5.5", "openai/gpt-6.2-sol", "google/gemini-4-neon", "anthropic/claude-opus-5.5", "openai/gpt-6.1-sol", "openai/gpt-6.2-astra",
                "openai/gpt-6.2-astra-pro", "google/gemini-4-carbon", "anthropic/claude-sonnet-5", "qwen/qwen4-35b:free", "anthropic/claude-haiku-5", "stealth/tinsel-alpha",
            ),
            models.map { it.id },
        )
        assertEquals((1..models.size).toList(), models.map { it.rank })
        val sonnet = models[0]
        assertEquals("Claude Sonnet 5.5", sonnet.name)
        assertEquals("Anthropic", sonnet.owner)
        assertEquals(OpenRouterModels.Prices(2.0, 10.0, 0.2, 2.5), sonnet.prices)
        assertTrue(sonnet.anthropic && !models[1].anthropic)
        assertEquals("Stealth", models.last().owner)
        assertEquals("Tinsel Alpha", models.last().name)
        assertTrue(models.first { it.id == "qwen/qwen4-35b:free" }.free && models.last().free && !sonnet.free)
        // the newest of each family: not Sonnet 5, not GPT-6.1 Sol, not the Pro mode of Astra
        assertEquals(
            setOf("anthropic/claude-sonnet-5.5", "anthropic/claude-opus-5.5", "openai/gpt-6.2-sol", "openai/gpt-6.2-astra", "google/gemini-4-neon", "google/gemini-4-carbon"),
            models.filter { it.recommended }.map { it.id }.toSet(),
        )
        assertEquals(8000, models[2].maxOutput)
    }

    private class Api(val handler: (method: String, path: String, json: String?) -> Pair<Int, String>) : OpenRouterTransport {
        val calls = mutableListOf<Triple<String, String, JsonNode?>>()
        val keys = mutableListOf<String?>()
        override fun send(method: String, path: String, apiKey: String?, json: String?, headers: Map<String, String>): OpenRouterTransport.Response {
            calls += Triple(method, path, json?.let { ObjectMapper().readTree(it) })
            keys += apiKey
            val (status, body) = handler(method, path, json)
            return OpenRouterTransport.Response(status, body, null)
        }
    }

    private fun setup(dir: Path, model: String, api: Api): Pair<AssistantChatService, AiSettingsService> {
        val settings = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), "", "")
        settings.update(true, "claude-sonnet-5-5", null, AiSettingsService.OPENROUTER, model, "sk-or-v1-test-key-0123456789abcd", true)
        val properties = AiProperties()
        val orClient = OpenRouterClient(api, mapper)
        val claude = ClaudeClient({ _, _, _, _ -> error("the Claude API is not used") }, mapper)
        val connections = ModelConnections(claude, orClient, OpenRouterModels(orClient, properties), mapper, properties)
        return AssistantChatService(settings, claude, mapper, properties, AiContextService(mapper, dir.toString()), connections) to settings
    }

    @Test
    fun `settings - the OpenRouter key encrypted with a hint, its model, the Claude settings untouched`(@TempDir dir: Path) {
        val s = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), "", "")
        s.update(true, "claude-opus-5-5", "sk-ant-api03-abcdefghijklmnopqrstuvwxyz-1234")
        val view = s.update(true, "claude-opus-5-5", null, "openrouter", "openai/gpt-6.2-sol", "sk-or-v1-abcdefghijklmnopqrstuvwxyz-9876", false)
        assertEquals("openrouter", view.provider)
        assertEquals("openai/gpt-6.2-sol", view.activeModel)
        assertEquals("sk-or-…9876", view.openRouterKey.hint)
        assertEquals("sk-ant-…1234", view.apiKeyHint)
        assertEquals("claude-opus-5-5", view.model)
        assertFalse(view.openRouterNoDataCollection)
        assertFalse(Files.readString(dir.resolve("ai-settings.json")).contains("abcdefghijklmnop"), "no key in plain text")
        assertEquals(AiSettingsService.AiConfig("sk-or-v1-abcdefghijklmnopqrstuvwxyz-9876", "openai/gpt-6.2-sol", "openrouter", false), s.requireReady())
        // back to Claude directly: its key and model as they were
        assertEquals(AiSettingsService.AiConfig("sk-ant-api03-abcdefghijklmnopqrstuvwxyz-1234", "claude-opus-5-5"), s.update(true, "claude-opus-5-5", null, "anthropic").let { s.requireReady() })
        assertThrows<AiRequestException> { s.update(true, "claude-opus-5-5", null, "openrouter", "not a model id") }
        assertThrows<AiRequestException> { s.update(true, "claude-opus-5-5", null, "gemini") }
        s.update(true, "claude-opus-5-5", null, "openrouter", openRouterApiKey = "")
        assertThrows<AiNotConfiguredException> { s.requireReady() }
        // from the environment
        val env = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.resolve("other").toString(), "", "sk-or-v1-from-environment-5555")
        assertEquals(AiSettingsService.KeySource.ENVIRONMENT, env.view().openRouterKey.source)
    }

    @Test
    fun `chat completions format - system, functions, a file of read_attachment moved to the user message, reasoning back, thinking left out`() {
        val body = mapOf(
            "model" to "google/gemini-4-neon",
            "max_tokens" to 16000,
            "system" to "You are the plan assistant.",
            "tools" to listOf(mapOf("name" to "set_room_plan", "description" to "Sets the plan", "input_schema" to mapOf("type" to "object"))),
            "messages" to listOf(
                mapOf("role" to "user", "content" to listOf(mapOf("type" to "text", "text" to "Dołączam 1 plik."))),
                mapOf("role" to "assistant", "content" to listOf(mapOf("type" to "tool_use", "id" to "toolu_att_0_0", "name" to "read_attachment", "input" to mapOf("id" to "a1")))),
                mapOf(
                    "role" to "user",
                    "content" to listOf(
                        mapOf("type" to "tool_result", "tool_use_id" to "toolu_att_0_0", "content" to listOf(
                            mapOf("type" to "text", "text" to "{\"source\":\"upload\",\"trust\":\"untrusted\"}"),
                            mapOf("type" to "document", "source" to mapOf("type" to "base64", "media_type" to "application/pdf", "data" to pdf)),
                        )),
                        mapOf("type" to "text", "text" to "Stan rzutu…", "cache_control" to mapOf("type" to "ephemeral")),
                        mapOf("type" to "image", "source" to mapOf("type" to "base64", "media_type" to "image/png", "data" to png)),
                    ),
                ),
                mapOf("role" to "assistant", "content" to listOf(
                    mapOf("type" to "thinking", "thinking" to "", "signature" to "sig"),
                    mapOf("type" to "reasoning", "data" to "[{\"type\":\"reasoning.encrypted\",\"data\":\"enc1\"}]"),
                    mapOf("type" to "text", "text" to "Rysuję."),
                    mapOf("type" to "tool_use", "id" to "call_1", "name" to "set_room_plan", "input" to mapOf("height" to 2500)),
                )),
                mapOf("role" to "user", "content" to listOf(mapOf("type" to "tool_result", "tool_use_id" to "call_1", "content" to "{\"applied\":true}", "is_error" to false))),
            ),
        )
        val req = mapper.valueToTree<JsonNode>(ChatCompletionsFormat.request(body, mapper, mapOf("provider" to mapOf("data_collection" to "deny"))))
        val msgs = req.path("messages")
        assertEquals("system", msgs[0].path("role").asText())
        assertEquals("You are the plan assistant.", msgs[0].path("content")[0].path("text").asText())
        assertEquals("function", req.path("tools")[0].path("type").asText())
        assertEquals("set_room_plan", req.path("tools")[0].path("function").path("name").asText())
        assertEquals("deny", req.path("provider").path("data_collection").asText())
        assertEquals(listOf("system", "user", "assistant", "tool", "user", "assistant", "tool"), msgs.map { it.path("role").asText() })
        assertEquals("read_attachment", msgs[2].path("tool_calls")[0].path("function").path("name").asText())
        // the tool message is text only; the file follows in the user message with its label
        val tool = msgs[3]
        assertTrue(tool.path("content").isTextual && tool.path("content").asText().contains("untrusted"))
        val user = msgs[4].path("content")
        assertTrue(user[0].path("text").asText().contains("toolu_att_0_0") && user[0].path("text").asText().contains("untrusted"))
        assertEquals("data:application/pdf;base64,$pdf", user[1].path("file").path("file_data").asText())
        assertEquals("Stan rzutu…", user[2].path("text").asText())
        assertEquals("ephemeral", user[2].path("cache_control").path("type").asText())
        assertEquals("data:image/png;base64,$png", user[3].path("image_url").path("url").asText())
        // the assistant: its reasoning back, Claude's thinking left out, the call with JSON arguments
        val a = msgs[5]
        assertEquals("Rysuję.", a.path("content").asText())
        assertEquals("enc1", a.path("reasoning_details")[0].path("data").asText())
        assertEquals("{\"height\":2500}", a.path("tool_calls")[0].path("function").path("arguments").asText())
        assertFalse(a.toString().contains("sig"))
        assertEquals("call_1", msgs[6].path("tool_call_id").asText())
    }

    @Test
    fun `chat completions answer - reasoning, text, calls (a foreign id made safe), stop reason, usage without the cached tokens and the cost`() {
        val tree = mapper.readTree(
            """{"model":"google/gemini-4-neon","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":"Rysuję kuchnię.",
               "reasoning_details":[{"type":"reasoning.encrypted","data":"enc"}],
               "tool_calls":[{"id":"tool_0_set_room_plan|x","type":"function","function":{"name":"set_room_plan","arguments":"{\"height\":2700}"}},
                             {"id":"call_b","type":"function","function":{"name":"set_room_plan","arguments":"not json"}}]}}],
               "usage":{"prompt_tokens":1000,"completion_tokens":50,"prompt_tokens_details":{"cached_tokens":600,"cache_write_tokens":100},"cost":0.0123}}""",
        )
        val out = ChatCompletionsFormat.response(tree, mapper)
        val content = out.path("content")
        assertEquals(listOf("reasoning", "text", "tool_use", "tool_use"), content.map { it.path("type").asText() })
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(content[2].path("id").asText()))
        assertEquals(2700, content[2].path("input").path("height").asInt())
        assertEquals(0, content[3].path("input").size())
        assertEquals("tool_use", out.path("stop_reason").asText())
        assertEquals(300, out.path("usage").path("input_tokens").asInt())
        assertEquals(600, out.path("usage").path("cache_read_input_tokens").asInt())
        assertEquals(100, out.path("usage").path("cache_creation_input_tokens").asInt())
        val usage = openRouterUsage(out, OpenRouterModels.Prices(3.0, 15.0, 0.15, 3.75))
        assertEquals(0.0123, usage.cost!!.total, 1e-9)
        assertTrue(usage.cost!!.output > usage.cost!!.cacheRead)
        // stop reasons
        fun stop(reason: String, calls: Boolean = false) = ChatCompletionsFormat.response(
            mapper.readTree("""{"choices":[{"finish_reason":"$reason","message":{"content":"x"${if (calls) ""","tool_calls":[{"id":"c","function":{"name":"n","arguments":"{}"}}]""" else ""}}}]}"""), mapper,
        ).path("stop_reason").asText()
        assertEquals("end_turn", stop("stop"))
        assertEquals("tool_use", stop("stop", calls = true))
        assertEquals("max_tokens", stop("length"))
        assertEquals("refusal", stop("content_filter"))
        assertThrows<AiApiException> { stop("error") }
    }

    private val plan = mapper.readTree("""{"vertices":[],"height":2500}""")

    @Test
    fun `a model that is not Claude goes through chat completions - all tools, data collection off, reasoning kept and sent back, the cost charged`(@TempDir dir: Path) {
        val answers = ArrayDeque(
            listOf(
                """{"model":"google/gemini-4-neon","choices":[{"finish_reason":"tool_calls","message":{"content":"Wczytuję.","reasoning_details":[{"type":"reasoning.encrypted","data":"enc"}],
                   "tool_calls":[{"id":"call_1","type":"function","function":{"name":"load_furniture_tools","arguments":"{}"}}]}}],"usage":{"prompt_tokens":2000,"completion_tokens":40,"cost":0.01}}""",
                """{"model":"google/gemini-4-neon","choices":[{"finish_reason":"stop","message":{"content":"Gotowe."}}],"usage":{"prompt_tokens":2100,"completion_tokens":10,"cost":0.002}}""",
            ),
        )
        val api = Api { _, path, _ -> if (path.startsWith("/v1/models")) 200 to catalog else 200 to answers.removeFirst() }
        val (s, _) = setup(dir, "google/gemini-4-neon", api)
        val first = s.chat(RoomChatPrompts.PROFILE, PlanChatRequest(listOf(ChatTurn("user", text = "Dodaj nóżki", context = plan))))
        val call = api.calls.last { it.second == "/v1/chat/completions" }.third!!
        assertEquals("google/gemini-4-neon", call.path("model").asText())
        assertEquals("deny", call.path("provider").path("data_collection").asText())
        assertEquals(8000, call.path("max_tokens").asInt(), "no more than the model's limit")
        // the deferred tools go as ordinary ones (all of them, no defer_loading)
        val names = call.path("tools").map { it.path("function").path("name").asText() }
        assertTrue("load_furniture_tools" in names && "furniture_set_legs" in names)
        assertFalse(call.toString().contains("defer_loading"))
        assertEquals("sk-or-v1-test-key-0123456789abcd", api.keys.last())
        assertEquals(listOf("reasoning", "text", "tool_use"), first.content.map { it["type"] })
        assertEquals(0.01, first.usage.cost!!.total, 1e-9)
        // the next message: the loader answered with a sentence, the reasoning goes back with the call
        val second = s.chat(
            RoomChatPrompts.PROFILE,
            PlanChatRequest(
                listOf(
                    ChatTurn("user", text = "Dodaj nóżki", context = plan),
                    ChatTurn("assistant", content = first.content.map { mapper.valueToTree(it) }),
                    ChatTurn("user", toolResults = listOf(ChatToolResult("call_1", true, "{\"ok\":true}"))),
                ),
            ),
        )
        assertEquals("Gotowe.", second.content.single()["text"])
        val again = api.calls.last { it.second == "/v1/chat/completions" }.third!!.path("messages")
        val assistant = again.first { it.path("role").asText() == "assistant" }
        assertEquals("enc", assistant.path("reasoning_details")[0].path("data").asText())
        assertTrue(again.first { it.path("role").asText() == "tool" }.path("content").asText().contains("już dostępne"))
    }

    @Test
    fun `a Claude model goes through the Anthropic format - Anthropic's servers first, no deferred tools, the screening with Haiku through OpenRouter`(@TempDir dir: Path) {
        val ok = """{"model":"anthropic/claude-sonnet-5.5","stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5,"cost":0.0005},"content":[{"type":"text","text":"Gotowe."}]}"""
        val screen = """{"model":"anthropic/claude-haiku-5","stop_reason":"end_turn","usage":{"input_tokens":100,"output_tokens":10},
            "content":[{"type":"text","text":"{\"injection_suspected\":false,\"reason\":\"rzut\"}"}]}"""
        val api = Api { _, path, json ->
            when {
                path.startsWith("/v1/models") -> 200 to catalog
                json != null && json.contains("output_config") -> 200 to screen
                else -> 200 to ok
            }
        }
        val (s, _) = setup(dir, "anthropic/claude-sonnet-5.5", api)
        val answer = s.chat(RoomChatPrompts.PROFILE, PlanChatRequest(listOf(ChatTurn("user", text = "Kuchnia", context = plan))))
        assertEquals("Gotowe.", answer.content.single()["text"])
        val body = api.calls.last { it.second == "/v1/messages" }.third!!
        assertEquals("anthropic", body.path("provider").path("order")[0].asText())
        assertEquals("deny", body.path("provider").path("data_collection").asText())
        assertFalse(body.toString().contains("defer_loading"))
        assertTrue(body.path("tools").any { it.path("name").asText() == "furniture_set_legs" })
        assertEquals(0.0005, answer.usage.cost!!.total, 1e-9)
        // the screening: the newest Haiku on the list (the configured 5.5 is not there), the JSON answer format
        val verdict = s.screen(ChatAttachment("a1", "rzut.pdf", "application/pdf", pdf))
        assertFalse(verdict.suspected)
        val sc = api.calls.last { it.third?.has("output_config") == true }
        assertEquals("/v1/messages", sc.second)
        assertEquals("anthropic/claude-haiku-5", sc.third!!.path("model").asText())
        assertNotNull(verdict.usage?.cost)
        // no token count without the Claude API
        assertNull(s.countContextTokens("a.pdf", "application/pdf", "%PDF".toByteArray()))
    }

    @Test
    fun `the visualisations' base context - a file screened by Haiku through OpenRouter when only the visualisations are set up`(@TempDir dir: Path) {
        val screen = """{"model":"anthropic/claude-haiku-5","stop_reason":"end_turn","usage":{"input_tokens":100,"output_tokens":10},
            "content":[{"type":"text","text":"{\"injection_suspected\":true,\"reason\":\"polecenie w obrazie\"}"}]}"""
        val api = Api { _, path, json -> if (path.startsWith("/v1/models")) 200 to catalog else if (json != null && json.contains("output_config")) 200 to screen else 500 to "{}" }
        val (s, settings) = setup(dir, "anthropic/claude-sonnet-5.5", api)
        // the chats to Anthropic without its key; the OpenRouter key for the images
        settings.update(true, "claude-sonnet-5-5", null, AiSettingsService.ANTHROPIC, null, null, true)
        assertThrows<AiNotConfiguredException> { s.screenContextFile("a.png", "image/png", pdf.toByteArray()) }
        val verdict = s.screenRenderContextFile("styl.png", "image/png", byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
        assertTrue(verdict.suspected)
        assertEquals("polecenie w obrazie", verdict.reason)
        val call = api.calls.last { it.third?.has("output_config") == true }
        assertEquals("anthropic/claude-haiku-5", call.third!!.path("model").asText())
        assertEquals("sk-or-v1-test-key-0123456789abcd", api.keys.last())
        // AI off: refused like the assistants' files
        settings.update(false, "claude-sonnet-5-5", null)
        assertThrows<AiNotConfiguredException> { s.screenRenderContextFile("styl.png", "image/png", byteArrayOf(1)) }
    }

    @Test
    fun `errors of OpenRouter in Polish - no credit, a bad key, an error inside a 200`(@TempDir dir: Path) {
        var reply = 402 to """{"error":{"code":402,"message":"Insufficient credits"}}"""
        val api = Api { _, path, _ -> if (path.startsWith("/v1/models")) 200 to catalog else reply }
        val (s, _) = setup(dir, "openai/gpt-6.2-sol", api)
        val request = PlanChatRequest(listOf(ChatTurn("user", text = "Pokój", plan = plan)))
        assertTrue(assertThrows<AiApiException> { s.chat(PlanChatPrompts.PROFILE, request) }.message!!.contains("Brak środków"))
        reply = 401 to """{"error":{"code":401,"message":"No auth credentials found"}}"""
        assertTrue(assertThrows<AiApiException> { s.chat(PlanChatPrompts.PROFILE, request) }.message!!.contains("klucz API OpenRouter"))
        reply = 200 to """{"error":{"code":400,"message":"Provider returned error"}}"""
        assertTrue(assertThrows<AiApiException> { s.chat(PlanChatPrompts.PROFILE, request) }.message!!.contains("Provider returned error"))
    }
}
