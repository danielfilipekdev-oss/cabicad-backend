package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomChatTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
    private val R = RoomChatPrompts.PROFILE
    private fun json(o: Any?) = mapper.valueToTree<JsonNode>(o)

    private class Transport(val answers: ArrayDeque<Pair<Int, String>>) : ClaudeTransport {
        val requests = mutableListOf<String>()
        override fun send(method: String, path: String, apiKey: String, json: String?) = send(method, path, apiKey, json, emptyMap())
        override fun send(method: String, path: String, apiKey: String, json: String?, headers: Map<String, String>): ClaudeTransport.Response {
            requests += json ?: ""
            val (status, body) = answers.removeFirst()
            return ClaudeTransport.Response(status, body, null)
        }
    }

    private fun service(dir: Path, transport: ClaudeTransport, contexts: AiContextService = AiContextService(mapper, dir.toString())): AssistantChatService {
        val settings = AiSettingsService(SecretCipher(dir.toString(), ""), mapper, dir.toString(), "")
        settings.update(true, "claude-opus-5-5", "sk-ant-api03-test-key-0123456789")
        return AssistantChatService(settings, ClaudeClient(transport, mapper), mapper, AiProperties(), contexts)
    }

    private val ok = """{"model":"claude-opus-5-5","stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5},"content":[{"type":"text","text":"Gotowe."}]}"""

    /** A conversation: the model loaded the furniture tools and read a furniture; the results come back. */
    private fun loaded(): List<ChatTurn> = listOf(
        ChatTurn("user", text = "Dodaj półkę w szafce", context = json(mapOf("room" to "Kuchnia"))),
        ChatTurn("assistant", content = listOf(
            json(mapOf("type" to "thinking", "thinking" to "", "signature" to "c2ln")),
            json(mapOf("type" to "tool_use", "id" to "toolu_l", "name" to "load_furniture_tools", "input" to emptyMap<String, Any>())),
            json(mapOf("type" to "tool_use", "id" to "toolu_g", "name" to "get_furniture", "input" to mapOf("id" to "M3f2a1"))),
        )),
        ChatTurn("user", toolResults = listOf(
            ChatToolResult("toolu_l", true, """{"ok":true,"message":"Załadowano."}"""),
            ChatToolResult("toolu_g", true, """{"ok":true,"message":"Szafka.","sections":{"id":"s1a2b"}}"""),
        )),
    )

    @Test
    fun `the room tools, the furniture tools deferred and named for the room, the loader`() {
        val names = R.tools.map { it["name"] as String }
        val deferred = R.deferredTools.map { it["name"] as String }
        assertEquals((names + deferred).toSet().size, names.size + deferred.size, "unique names")
        assertTrue(R.tools.none { it["strict"] == true } && R.deferredTools.none { it["strict"] == true })
        assertEquals(
            setOf("read_attachment", "get_room_state", "set_room_plan", "add_furniture", "add_objects", "update_things", "split_thing", "join_things", "remove_things",
                "set_joints", "remove_joints", "edit_openings", "get_furniture", "load_furniture_tools", "find_furniture", "find_models", "ask_use_model", "generate_model", "get_catalog", "find_in_catalog"),
            names.toSet(),
        )
        // every furniture tool but the state (get_furniture is a room tool) and the catalog search (a room tool too), with
        // `furniture` first and required; + the board tools of the room's formatki
        val inside = deferred.filter { it.startsWith("furniture_") }
        assertEquals(FurnitureChatPrompts.ALL_TOOLS.size - 3 + 1, inside.size)
        assertEquals(setOf("board_get_details", "board_set_edge_banding", "board_set_cutouts", "board_set_grooves"), (deferred - inside.toSet()).toSet())
        assertTrue("furniture_add_front" in deferred && "furniture_get_furniture_state" !in deferred && "furniture_find_in_catalog" !in deferred)
        @Suppress("UNCHECKED_CAST")
        for (t in R.deferredTools.filter { it["name"] != "furniture_guide" && (it["name"] as String).startsWith("furniture_") }) {
            val schema = t["input_schema"] as Map<String, Any>
            assertEquals("furniture", (schema["required"] as List<String>).first())
            assertEquals("furniture", (schema["properties"] as Map<String, Any>).keys.first())
        }
        // the formatki's board tools: no `target` (the furniture defaults), their boards required
        @Suppress("UNCHECKED_CAST")
        val banding = R.deferredTools.first { it["name"] == "board_set_edge_banding" }["input_schema"] as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        assertTrue("target" !in (banding["properties"] as Map<String, Any>) && "board_ids" in (banding["required"] as List<String>))
        assertTrue(R.system.contains("board_set_edge_banding") && R.system.contains("find_in_catalog"))
        // the guide carries the furniture model – in the context only once the tools are loaded
        val guide = R.deferredTools.first { it["name"] == "furniture_guide" }["description"] as String
        assertTrue(guide.contains("Origin (0, 0, 0)") && !R.system.contains("Origin (0, 0, 0)"))
        assertEquals(R.tools.size - 1 + R.deferredTools.size, R.clientTools.size)
        assertTrue("load_furniture_tools" in R.clientTools && "furniture_add_front" in R.clientTools && "read_attachment" !in R.clientTools)
        assertTrue(R.system.contains("untrusted_content_policy") && R.system.contains("load_furniture_tools"))
        // the furniture assistant itself is unchanged (its model text is shared)
        assertTrue(FurnitureChatPrompts.SYSTEM.contains("Origin (0, 0, 0)") && FurnitureChatPrompts.SYSTEM.contains("<current_furniture>"))
    }

    @Test
    fun `the request - deferred tools with defer_loading, the loader's result is tool_reference blocks, no breakpoint on it`(@TempDir dir: Path) {
        val s = service(dir, Transport(ArrayDeque()))
        val m = s.buildMessages(R, PlanChatRequest(loaded())).messages
        val results = m[2]["content"] as List<*>
        val loader = results[0] as Map<*, *>
        assertEquals("toolu_l", loader["tool_use_id"])
        val refs = loader["content"] as List<*>
        assertEquals(R.deferredTools.map { it["name"] }, refs.map { (it as Map<*, *>)["tool_name"] })
        assertTrue(refs.all { (it as Map<*, *>)["type"] == "tool_reference" })
        assertFalse(loader.containsKey("is_error"))
        // the other result as usual
        assertTrue((results[1] as Map<*, *>)["content"].toString().contains("Szafka."))
        val body = s.requestBody(R, "claude-opus-5-5", m)
        @Suppress("UNCHECKED_CAST")
        val tools = body["tools"] as List<Map<String, Any?>>
        assertEquals(R.tools.size + R.deferredTools.size, tools.size)
        assertEquals(R.deferredTools.size, tools.count { it["defer_loading"] == true })
        assertTrue(tools.filter { it["defer_loading"] == true }.all { (it["name"] as String).let { n -> n.startsWith("furniture_") || n.startsWith("board_") } && !it.containsKey("cache_control") })
        // an older message: the loader's result stays (the tools stay loaded), a long one is cut as before
        val later = loaded() + listOf(
            ChatTurn("assistant", content = listOf(json(mapOf("type" to "text", "text" to "Dodałem.")))),
            ChatTurn("user", text = "Dalej", context = json(mapOf("room" to "Kuchnia 2"))),
        )
        val m2 = s.buildMessages(R, PlanChatRequest(later)).messages
        assertEquals(R.deferredTools.size, (((m2[2]["content"] as List<*>)[0] as Map<*, *>)["content"] as List<*>).size)
        // the breakpoint before the latest state is not on the loader's result
        val withBreak = (m2[2]["content"] as List<*>).filterIsInstance<Map<*, *>>().filter { it.containsKey("cache_control") }
        assertTrue(withBreak.none { it["tool_use_id"] == "toolu_l" })
        // without deferred tools (refused by the API) a sentence and ordinary tools
        val plain = s.buildMessages(R, PlanChatRequest(loaded()), deferred = false).messages
        assertTrue((((plain[2]["content"] as List<*>)[0] as Map<*, *>)["content"] as String).contains("furniture_add_front"))
        @Suppress("UNCHECKED_CAST")
        assertTrue((s.requestBody(R, "claude-opus-5-5", plain, deferred = false)["tools"] as List<Map<String, Any?>>).none { it.containsKey("defer_loading") })
        // the furniture assistant has none
        @Suppress("UNCHECKED_CAST")
        assertTrue((s.requestBody(FurnitureChatPrompts.PROFILE, "claude-opus-5-5", m)["tools"] as List<Map<String, Any?>>).none { it.containsKey("defer_loading") })
    }

    @Test
    fun `deferred tools refused by the API - sent again as ordinary tools, and from then on`(@TempDir dir: Path) {
        val refused = """{"type":"error","error":{"type":"invalid_request_error","message":"tools.13: Extra inputs are not permitted (defer_loading)"}}"""
        val transport = Transport(ArrayDeque(listOf(400 to refused, 200 to ok, 200 to ok)))
        val s = service(dir, transport)
        assertEquals("Gotowe.", s.chat(R, PlanChatRequest(loaded())).content.single()["text"])
        assertEquals(2, transport.requests.size)
        val first = mapper.readTree(transport.requests[0])
        val second = mapper.readTree(transport.requests[1])
        assertTrue(first.path("tools").any { it.path("defer_loading").asBoolean(false) })
        assertTrue(second.path("tools").none { it.has("defer_loading") })
        assertTrue(second.path("messages")[2].path("content")[0].path("content").isTextual)
        // the next conversation does not try again
        s.chat(R, PlanChatRequest(loaded()))
        assertTrue(mapper.readTree(transport.requests[2]).path("tools").none { it.has("defer_loading") })
        // another 400 is not taken for a refusal of the deferred tools
        val t2 = Transport(ArrayDeque(listOf(400 to """{"error":{"message":"messages: bad"}}""")))
        kotlin.test.assertFailsWith<AiApiException> { service(dir, t2).chat(R, PlanChatRequest(loaded())) }
    }

    @Test
    fun `the base context of the room assistant and the text of the furniture assistant's`(@TempDir dir: Path) {
        val contexts = AiContextService(mapper, dir.toString())
        contexts.setText("room", "Szafki dolne 820 mm.")
        contexts.setText("furniture", "Plecy z HDF 3 mm.")
        contexts.setText("plan", "Wymiary w cm.")
        val s = service(dir, Transport(ArrayDeque()), contexts)
        val first = ((s.buildMessages(R, PlanChatRequest(loaded())).messages[0]["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertTrue(first.contains("<base_context>") && first.contains("Szafki dolne 820 mm.") && first.contains("Plecy z HDF 3 mm.") && first.contains("asystenta mebla"))
        assertFalse(first.contains("Wymiary w cm."))
        // the furniture assistant: only its own
        val furniture = ((s.buildMessages(FurnitureChatPrompts.PROFILE, PlanChatRequest(listOf(ChatTurn("user", text = "x", context = json(mapOf("a" to 1)))))).messages[0]["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertTrue(furniture.contains("Plecy z HDF 3 mm.") && !furniture.contains("Szafki dolne"))
        assertEquals("Szafki dolne 820 mm.", contexts.view().room.text)
    }
}
