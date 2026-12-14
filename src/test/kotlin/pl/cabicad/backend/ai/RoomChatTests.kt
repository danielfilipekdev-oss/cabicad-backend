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

    private fun service(dir: Path, transport: OpenRouterTransport, contexts: AiContextService = AiContextService(mapper, dir.toString())) =
        TestAi.service(dir, mapper, transport, contexts)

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
        // the guide carries the furniture model (a tool of the request – not in the system prompt)
        val guide = R.deferredTools.first { it["name"] == "furniture_guide" }["description"] as String
        assertTrue(guide.contains("Origin (0, 0, 0)") && !R.system.contains("Origin (0, 0, 0)"))
        assertEquals(R.tools.size - 1 + R.deferredTools.size, R.clientTools.size)
        assertTrue("load_furniture_tools" in R.clientTools && "furniture_add_front" in R.clientTools && "read_attachment" !in R.clientTools)
        assertTrue(R.system.contains("untrusted_content_policy") && R.system.contains("load_furniture_tools"))
        // the furniture assistant itself is unchanged (its model text is shared)
        assertTrue(FurnitureChatPrompts.SYSTEM.contains("Origin (0, 0, 0)") && FurnitureChatPrompts.SYSTEM.contains("<current_furniture>"))
    }

    @Test
    fun `the request - the deferred tools go with the others, the loader's result is a sentence, a request sent once`(@TempDir dir: Path) {
        val transport = FakeOpenRouter.queued(ArrayDeque(listOf(200 to ok)))
        val s = service(dir, transport)
        val m = s.buildMessages(R, PlanChatRequest(loaded())).messages
        val results = m[2]["content"] as List<*>
        val loader = results[0] as Map<*, *>
        assertEquals("toolu_l", loader["tool_use_id"])
        assertTrue((loader["content"] as String).contains("furniture_add_front"))
        assertFalse(loader.containsKey("is_error"))
        // the other result as usual
        assertTrue((results[1] as Map<*, *>)["content"].toString().contains("Szafka."))
        @Suppress("UNCHECKED_CAST")
        val tools = s.requestBody(R, TestAi.MODEL, m)["tools"] as List<Map<String, Any?>>
        assertEquals(R.tools.size + R.deferredTools.size, tools.size)
        assertTrue(tools.none { it.containsKey("defer_loading") })
        // the chat: one request to OpenRouter's Anthropic format, the furniture tools in it
        assertEquals("Gotowe.", s.chat(R, PlanChatRequest(loaded())).content.single()["text"])
        assertEquals(listOf("/v1/messages"), transport.paths)
        val sent = mapper.readTree(transport.requests.single())
        assertTrue(sent.path("tools").any { it.path("name").asText() == "furniture_add_front" })
        assertFalse(transport.requests.single().contains("tool_reference") || transport.requests.single().contains("defer_loading"))
    }

    @Test
    fun `the base context of the room assistant and the text of the furniture assistant's`(@TempDir dir: Path) {
        val contexts = AiContextService(mapper, dir.toString())
        contexts.setText("room", "Szafki dolne 820 mm.")
        contexts.setText("furniture", "Plecy z HDF 3 mm.")
        contexts.setText("plan", "Wymiary w cm.")
        val s = service(dir, FakeOpenRouter.queued(ArrayDeque()), contexts)
        val first = ((s.buildMessages(R, PlanChatRequest(loaded())).messages[0]["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertTrue(first.contains("<base_context>") && first.contains("Szafki dolne 820 mm.") && first.contains("Plecy z HDF 3 mm.") && first.contains("asystenta mebla"))
        assertFalse(first.contains("Wymiary w cm."))
        // the furniture assistant: only its own
        val furniture = ((s.buildMessages(FurnitureChatPrompts.PROFILE, PlanChatRequest(listOf(ChatTurn("user", text = "x", context = json(mapOf("a" to 1)))))).messages[0]["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertTrue(furniture.contains("Plecy z HDF 3 mm.") && !furniture.contains("Szafki dolne"))
        assertEquals("Szafki dolne 820 mm.", contexts.view().room.text)
    }
}
