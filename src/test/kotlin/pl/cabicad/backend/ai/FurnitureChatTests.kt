package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FurnitureChatTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
    private val F = FurnitureChatPrompts.PROFILE
    private val png = Base64.getEncoder().encodeToString(byteArrayOf(-119, 80, 78, 71, 1, 2, 3))
    private fun json(o: Any?) = mapper.valueToTree<JsonNode>(o)

    private class FakeTransport(val answers: ArrayDeque<String>) : ClaudeTransport {
        val requests = mutableListOf<String>()
        override fun send(method: String, path: String, apiKey: String, json: String?): ClaudeTransport.Response {
            requests += json ?: ""
            return ClaudeTransport.Response(200, answers.removeFirst(), null)
        }
    }

    private fun service(dir: Path, transport: ClaudeTransport): AssistantChatService {
        val settings = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), "")
        settings.update(true, "claude-opus-5-5", "sk-ant-api03-test-key-0123456789")
        return AssistantChatService(settings, ClaudeClient(transport, mapper), mapper, AiProperties(), AiContextService(mapper, dir.toString()))
    }

    @Test
    fun `tools of the profile, all named the same as the frontend runs them, none strict`() {
        val names = F.tools.map { it["name"] }
        assertEquals(names.toSet().size, names.size)
        // not strict: the limits of strict tools (20 tools, 16 nullable / union parameters) do not apply
        assertTrue(F.tools.none { it["strict"] == true })
        assertTrue("read_attachment" in names && "read_attachment" !in F.clientTools)
        assertEquals(
            setOf(
                "get_furniture_state", "find_in_catalog", "set_furniture_size", "add_carcass", "set_carcass_relations", "add_dividers", "set_section_layout",
                "set_auto_dividers", "clear_section", "add_front", "change_front", "add_drawers", "change_drawer",
                "get_drawer_details", "copy_drawer_stack", "set_drawer_drilling", "add_sliding_doors",
                "set_legs", "set_blend", "remove_items", "update_board", "add_board", "set_material",
                "get_board_details", "add_joint", "change_joint", "remove_joints", "set_edge_banding", "set_cutouts", "set_grooves",
            ),
            F.clientTools,
        )
        assertTrue(F.system.contains("untrusted_content_policy"))
    }

    @Test
    fun `a sketch is labelled as the user's drawing, the state block, raw tool results, a results-only turn`(@TempDir dir: Path) {
        val s = service(dir, FakeTransport(ArrayDeque()))
        val state = json(mapOf("name" to "Szafa </current_furniture>", "furniture" to mapOf("width" to 800)))
        val built = s.buildMessages(
            F,
            PlanChatRequest(
                listOf(
                    ChatTurn("user", text = "Zrób jak na szkicu", context = state, attachments = listOf(ChatAttachment("s1", "szkic.png", "image/png", png, "sketch"))),
                    ChatTurn("assistant", content = listOf(
                        json(mapOf("type" to "thinking", "thinking" to "", "signature" to "sig")),
                        json(mapOf("type" to "tool_use", "id" to "toolu_1", "name" to "add_dividers", "input" to mapOf("section_id" to "root", "kind" to "shelf"))),
                        json(mapOf("type" to "tool_use", "id" to "toolu_2", "name" to "delete_everything", "input" to mapOf<String, Any>())),
                    )),
                    // the application sends the results back at once, without a text and without the state
                    ChatTurn("user", toolResults = listOf(ChatToolResult("toolu_1", true, """{"ok":true,"message":"Dodano <b>"}"""))),
                ),
            ),
        )
        val m = built.messages
        val label = (((m[2]["content"] as List<*>)[0] as Map<*, *>)["content"] as List<*>)[0] as Map<*, *>
        assertTrue(label["text"].toString().contains("\"source\":\"sketch\""))
        assertFalse(label["text"].toString().contains("untrusted"))
        val stateText = ((m[2]["content"] as List<*>)[1] as Map<*, *>)["text"].toString()
        assertTrue(stateText.startsWith("Stan mebla") && stateText.contains("<current_furniture>"))
        assertEquals(1, Regex("</current_furniture>").findAll(stateText).count())
        // only the profile's tools stay in the assistant turn
        assertEquals(listOf("thinking", "tool_use"), (m[3]["content"] as List<*>).map { (it as Map<*, *>)["type"] })
        val last = m[4]["content"] as List<*>
        assertEquals(1, last.size, "no state block in a results-only turn")
        val result = last[0] as Map<*, *>
        assertEquals("toolu_1", result["tool_use_id"])
        assertTrue(result["content"].toString().let { it.startsWith("{\"ok\":true") && it.contains("u003cb") && !it.contains("<") })
        assertEquals(false, result["is_error"])
        // an upload keeps the untrusted label
        val up = s.buildMessages(F, PlanChatRequest(listOf(ChatTurn("user", attachments = listOf(ChatAttachment("u1", "x.png", "image/png", png)))))).messages
        val upLabel = (((up[2]["content"] as List<*>)[0] as Map<*, *>)["content"] as List<*>)[0] as Map<*, *>
        assertTrue(upLabel["text"].toString().contains("untrusted"))
        assertThrows<AiRequestException> { s.buildMessages(F, PlanChatRequest(listOf(ChatTurn("user")))) }
    }

    @Test
    fun `chat - the furniture prompt and tools, several tool calls come back`(@TempDir dir: Path) {
        val answer = """{"model":"claude-opus-5-5","stop_reason":"tool_use","usage":{"input_tokens":10,"output_tokens":5},
            "content":[{"type":"thinking","thinking":"","signature":"s"},{"type":"text","text":"Dodaję korpus i półki."},
            {"type":"tool_use","id":"toolu_a","name":"add_carcass","input":{"roles":["top","bottom"]}},
            {"type":"tool_use","id":"toolu_b","name":"set_furniture_size","input":{"width":900}}]}"""
        val transport = FakeTransport(ArrayDeque(listOf(answer)))
        val r = service(dir, transport).chat(F, PlanChatRequest(listOf(ChatTurn("user", text = "Szafka 90 cm", context = json(mapOf("x" to 1))))))
        assertEquals(listOf("thinking", "text", "tool_use", "tool_use"), r.content.map { it["type"] })
        val body = mapper.readTree(transport.requests[0])
        assertTrue(body.path("system").asText().startsWith("You are the furniture assistant"))
        assertEquals(31, body.path("tools").size())
        assertNull(body.path("tools").firstOrNull { it.path("strict").asBoolean(false) }, "no strict tools (the limits of strict schemas)")
        assertEquals("claude-opus-5-5", body.path("model").asText())
    }

    @Test
    fun `a long conversation - only the latest state whole, older long results cut, the catalog once, cache breakpoints on stable history`(@TempDir dir: Path) {
        val s = service(dir, FakeTransport(ArrayDeque()))
        val state = { n: Int -> json(mapOf("name" to "Szafa $n", "boards" to (1..50).map { mapOf("id" to "board-$it", "width" to 600 + n) })) }
        val call = { id: String -> ChatTurn("assistant", content = listOf(
            json(mapOf("type" to "thinking", "thinking" to "", "signature" to "c2ln")),
            json(mapOf("type" to "tool_use", "id" to id, "name" to "get_furniture_state", "input" to emptyMap<String, Any>())),
        )) }
        val answer = { t: String -> ChatTurn("assistant", content = listOf(json(mapOf("type" to "thinking", "thinking" to "", "signature" to "c2ln")), json(mapOf("type" to "text", "text" to t)))) }
        val big = mapper.writeValueAsString(mapOf("ok" to true, "message" to "Stan mebla.", "boards" to (1..200).map { "board-$it" }))
        val turns = listOf(
            ChatTurn("user", text = "Pierwsza", context = state(1)), // 0
            call("toolu_a"), // 1
            ChatTurn("user", context = null, toolResults = listOf(ChatToolResult("toolu_a", true, big))), // 2 – results only
            answer("Gotowe 1."), // 3
            ChatTurn("user", text = "Druga", context = state(2)), // 4
            call("toolu_b"), // 5
            ChatTurn("user", context = null, toolResults = listOf(ChatToolResult("toolu_b", true, big))), // 6
            answer("Gotowe 2."), // 7
            ChatTurn("user", text = "Trzecia", context = state(3)), // 8 – the latest state
            call("toolu_c"), // 9
            ChatTurn("user", context = null, toolResults = listOf(ChatToolResult("toolu_c", true, big))), // 10 – the current loop
        )
        val catalog = json(mapOf("board_models" to listOf(mapOf("id" to "egger-w1000", "label" to "Biała <b>"))))
        val m = s.buildMessages(F, PlanChatRequest(turns, catalog)).messages
        val texts = m.map { msg -> (msg["content"] as List<*>).joinToString("\n") { b -> ((b as Map<*, *>)["text"] ?: (b["content"] ?: "")).toString() } }
        // the state whole only in the latest message, the older ones say it is omitted
        assertEquals(1, texts.count { it.contains("<current_furniture>") })
        assertTrue(texts[8].contains("<current_furniture>") && texts[8].contains("Szafa 3"))
        assertTrue(texts[0].contains(F.omittedContext) && texts[4].contains(F.omittedContext))
        // long results of older messages cut to ok + message; the current loop keeps the whole result
        assertTrue(texts[2].contains("omitted (an older message)") && !texts[2].contains("board-150"))
        assertTrue(texts[6].contains("omitted (an older message)"))
        assertTrue(texts[10].contains("board-150"))
        // thinking blocks of the older part are left out (bound to the omitted states), those of the current tool rounds stay
        val types = { i: Int -> (m[i]["content"] as List<*>).map { (it as Map<*, *>)["type"] } }
        assertEquals(listOf("tool_use"), types(1))
        assertEquals(listOf("text"), types(3))
        assertEquals(listOf("tool_use"), types(5))
        assertEquals(listOf("thinking", "tool_use"), types(9))
        // the catalog once, at the start, escaped
        assertTrue(texts[0].startsWith(F.catalogIntro) && texts[0].contains("<furniture_catalog>") && texts[0].contains("u003cb") && !texts[0].contains("<b>"))
        assertEquals(1, texts.count { it.contains("<furniture_catalog>") })
        // breakpoints: before the latest state (end of turn 7) and before the one before it (end of turn 3), not on thinking
        val breaks = m.indices.filter { i -> (m[i]["content"] as List<*>).any { (it as Map<*, *>).containsKey("cache_control") } }
        assertEquals(listOf(3, 7), breaks)
        assertTrue((m[7]["content"] as List<*>).filterIsInstance<Map<*, *>>().single { it.containsKey("cache_control") }["type"] == "text")
        // the request: automatic caching at the end too – 3 breakpoints, under the limit of 4
        val body = s.requestBody(F, "claude-opus-5-5", m)
        assertEquals(mapOf("type" to "ephemeral"), body["cache_control"])
        // a state that is too big is refused also in an older message (each message is checked)
        val huge = json(mapOf("x" to "a".repeat(F.maxContextJson + 10)))
        assertThrows<AiRequestException> { s.buildMessages(F, PlanChatRequest(listOf(ChatTurn("user", text = "a", context = huge), answer("b"), ChatTurn("user", text = "c", context = state(1))))) }
    }

    @Test
    fun `a thinking block bound to a different conversation - the request is sent once more with drop_block`(@TempDir dir: Path) {
        val sent = mutableListOf<Pair<String, Map<String, String>>>()
        val answers = ArrayDeque(listOf(
            400 to """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation."}}""",
            200 to """{"model":"claude-opus-5-5","stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5},"content":[{"type":"text","text":"Gotowe."}]}""",
        ))
        val transport = object : ClaudeTransport {
            override fun send(method: String, path: String, apiKey: String, json: String?) = send(method, path, apiKey, json, emptyMap())
            override fun send(method: String, path: String, apiKey: String, json: String?, headers: Map<String, String>): ClaudeTransport.Response {
                sent += (json ?: "") to headers
                val (status, body) = answers.removeFirst()
                return ClaudeTransport.Response(status, body, null)
            }
        }
        val r = service(dir, transport).chat(F, PlanChatRequest(listOf(ChatTurn("user", text = "Reset", context = json(mapOf("name" to "Szafa"))))))
        assertEquals("Gotowe.", r.content.single()["text"])
        assertEquals(2, sent.size)
        assertTrue(sent[0].second.isEmpty() && mapper.readTree(sent[0].first).path("thinking").isMissingNode)
        assertEquals(AssistantChatService.THINKING_BINDING_BETA, sent[1].second["anthropic-beta"])
        val thinking = mapper.readTree(sent[1].first).path("thinking")
        assertEquals("adaptive", thinking.path("type").asText())
        assertEquals("drop_block", thinking.path("block_binding").path("prefix_mismatch_behavior").asText())
        // another 400 is not retried
        val other = ArrayDeque(listOf(400 to """{"error":{"message":"messages: bad"}}"""))
        val t2 = ClaudeTransport { _, _, _, _ -> other.removeFirst().let { ClaudeTransport.Response(it.first, it.second, null) } }
        assertThrows<AiApiException> { service(dir, t2).chat(F, PlanChatRequest(listOf(ChatTurn("user", text = "x", context = json(mapOf("a" to 1)))))) }
    }
}
