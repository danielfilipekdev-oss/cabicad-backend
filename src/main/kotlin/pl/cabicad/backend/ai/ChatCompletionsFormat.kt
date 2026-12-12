package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The Messages API format of the assistants ⇄ the Chat Completions format of OpenRouter, for the models that are
 * not Claude. The assistants keep building and reading the Messages format (`AssistantChatService`); here it is
 * translated on the way out and back:
 *  - `system` → a system message; tools → functions (`parameters` = `input_schema`);
 *  - `tool_use` blocks → `tool_calls` of the assistant message; `tool_result` blocks → `tool` messages (right after
 *    it, as the format requires);
 *  - files: a `tool` message takes only text, so a file a `read_attachment` result carries goes into the user message
 *    after the tool messages, with the same label (untrusted / sketch / view / base context) – the application's rule
 *    that untrusted content is data stays in the label and in the system prompt, the screening of the files too;
 *  - the model's reasoning (`reasoning_details`, e.g. Gemini's thought signatures needed with function calls) is kept
 *    in a `reasoning` block of the answer and sent back with it; Claude's thinking blocks are left out.
 */
object ChatCompletionsFormat {
    private val TOOL_ID = Regex("^[A-Za-z0-9_-]{1,100}$")

    /** A Messages API request body → a Chat Completions request body (`extra`: OpenRouter's fields, e.g. `provider`). */
    @Suppress("UNCHECKED_CAST")
    fun request(body: Map<String, Any?>, mapper: ObjectMapper, extra: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val out = mutableListOf<Map<String, Any?>>()
        val system = body["system"] as? String
        if (!system.isNullOrBlank()) out += mapOf("role" to "system", "content" to listOf(mapOf("type" to "text", "text" to system, "cache_control" to mapOf("type" to "ephemeral"))))
        for (m in (body["messages"] as? List<Map<String, Any?>>).orEmpty()) {
            val blocks: List<Map<String, Any?>> = when (val c = m["content"]) {
                is String -> listOf(mapOf("type" to "text", "text" to c))
                is List<*> -> c.filterIsInstance<Map<String, Any?>>()
                else -> emptyList()
            }
            if (m["role"] == "assistant") out += assistant(blocks, mapper)
            else out += user(blocks)
        }
        val tools = (body["tools"] as? List<Map<String, Any?>>).orEmpty().map { t ->
            mapOf("type" to "function", "function" to mapOf("name" to t["name"], "description" to t["description"], "parameters" to t["input_schema"]))
        }
        return linkedMapOf<String, Any?>("model" to body["model"], "max_tokens" to body["max_tokens"], "messages" to out).apply {
            if (tools.isNotEmpty()) put("tools", tools)
            putAll(extra)
        }
    }

    private fun assistant(blocks: List<Map<String, Any?>>, mapper: ObjectMapper): Map<String, Any?> {
        val text = blocks.filter { it["type"] == "text" }.joinToString("\n\n") { it["text"] as? String ?: "" }
        val calls = blocks.filter { it["type"] == "tool_use" }.map { b ->
            mapOf("id" to b["id"], "type" to "function", "function" to mapOf("name" to b["name"], "arguments" to mapper.writeValueAsString(b["input"] ?: emptyMap<String, Any>())))
        }
        val reasoning = blocks.lastOrNull { it["type"] == "reasoning" }?.get("data") as? String
        return linkedMapOf<String, Any?>("role" to "assistant", "content" to text.ifEmpty { null }).apply {
            if (calls.isNotEmpty()) put("tool_calls", calls)
            if (reasoning != null) runCatching { mapper.readTree(reasoning) }.getOrNull()?.takeIf { it.isArray && it.size() > 0 }?.let { put("reasoning_details", it) }
        }
    }

    /** The tool messages first (each answers a call of the previous assistant message), then the rest as a user message. */
    private fun user(blocks: List<Map<String, Any?>>): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>()
        val moved = mutableListOf<Map<String, Any?>>()
        for (b in blocks.filter { it["type"] == "tool_result" }) {
            val id = b["tool_use_id"] as? String ?: ""
            val texts = mutableListOf<String>()
            val files = mutableListOf<Map<String, Any?>>()
            when (val c = b["content"]) {
                is String -> texts += c
                is List<*> -> c.filterIsInstance<Map<String, Any?>>().forEach { p ->
                    when (p["type"]) {
                        "text" -> texts += p["text"] as? String ?: ""
                        "tool_reference" -> texts += "Narzędzie dostępne: ${p["tool_name"]}"
                        else -> part(p)?.let { files += it }
                    }
                }
            }
            val label = texts.joinToString("\n")
            if (files.isEmpty()) {
                out += mapOf("role" to "tool", "tool_call_id" to id, "content" to label.ifEmpty { "{}" })
            } else {
                out += mapOf("role" to "tool", "tool_call_id" to id, "content" to "$label\n(The content of this file follows in the next user message, labelled with this call id $id.)")
                moved += mapOf("type" to "text", "text" to "Content of the file returned by read_attachment (call $id) – $label")
                moved += files
            }
        }
        val rest = blocks.filter { it["type"] != "tool_result" }.mapNotNull { part(it) }
        if (moved.isNotEmpty() || rest.isNotEmpty()) out += mapOf("role" to "user", "content" to moved + rest)
        return out
    }

    /** A content block → a content part (text keeps its cache breakpoint; image / PDF as data URLs). */
    @Suppress("UNCHECKED_CAST")
    private fun part(b: Map<String, Any?>): Map<String, Any?>? = when (b["type"]) {
        "text" -> (b["text"] as? String)?.takeIf { it.isNotEmpty() }?.let { t ->
            if (b["cache_control"] != null) mapOf("type" to "text", "text" to t, "cache_control" to mapOf("type" to "ephemeral")) else mapOf("type" to "text", "text" to t)
        }
        "image" -> (b["source"] as? Map<String, Any?>)?.let { s -> mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:${s["media_type"]};base64,${s["data"]}")) }
        "document" -> (b["source"] as? Map<String, Any?>)?.let { s ->
            mapOf("type" to "file", "file" to mapOf("filename" to "plik.pdf", "file_data" to "data:${s["media_type"] ?: "application/pdf"};base64,${s["data"]}"))
        }
        else -> null
    }

    /**
     * A Chat Completions answer → the Messages API shape the assistants read: `content` (a `reasoning` block, text,
     * `tool_use` blocks), `stop_reason`, `model`, `usage` (input without the cached tokens, as in the Messages API;
     * `cost` – what OpenRouter charged).
     */
    fun response(tree: JsonNode, mapper: ObjectMapper): ObjectNode {
        val choice = tree.path("choices").path(0)
        if (!choice.isObject) throw AiApiException(502, "OpenRouter nie zwrócił odpowiedzi modelu.")
        val message = choice.path("message")
        val out = mapper.createObjectNode()
        out.put("model", tree.path("model").asText(""))
        val content = out.putArray("content")
        val details = message.path("reasoning_details")
        if (details.isArray && details.size() > 0) content.addObject().put("type", "reasoning").put("data", mapper.writeValueAsString(details))
        val text = message.path("content").let { c -> if (c.isTextual) c.asText() else if (c.isArray) c.filter { it.path("type").asText() == "text" }.joinToString("") { it.path("text").asText("") } else "" }
        if (text.isNotBlank()) content.addObject().put("type", "text").put("text", text)
        val calls = message.path("tool_calls").toList()
        calls.forEachIndexed { i, c ->
            val rawId = c.path("id").asText("")
            val id = if (TOOL_ID.matches(rawId)) rawId else "call_${i}_${Integer.toHexString(rawId.hashCode())}"
            val args = c.path("function").path("arguments")
            val input = (if (args.isTextual) runCatching { mapper.readTree(args.asText().ifBlank { "{}" }) }.getOrNull() else args) as? ObjectNode ?: mapper.createObjectNode()
            content.addObject().put("type", "tool_use").put("id", id).put("name", c.path("function").path("name").asText("")).set<JsonNode>("input", input)
        }
        out.put(
            "stop_reason",
            when (choice.path("finish_reason").asText("")) {
                "length" -> "max_tokens"
                "content_filter" -> "refusal"
                "error" -> throw AiApiException(502, "Model zakończył odpowiedź błędem (OpenRouter). Spróbuj ponownie albo wybierz inny model.")
                else -> if (calls.isNotEmpty()) "tool_use" else "end_turn"
            },
        )
        val u = tree.path("usage")
        val prompt = u.path("prompt_tokens").asInt(0)
        val cached = u.path("prompt_tokens_details").path("cached_tokens").asInt(0)
        val written = u.path("prompt_tokens_details").path("cache_write_tokens").asInt(0)
        val usage = out.putObject("usage")
        usage.put("input_tokens", maxOf(0, prompt - cached - written))
        usage.put("output_tokens", u.path("completion_tokens").asInt(0))
        usage.put("cache_read_input_tokens", cached)
        usage.put("cache_creation_input_tokens", written)
        if (u.path("cost").isNumber) usage.put("cost", u.path("cost").asDouble())
        return out
    }
}
