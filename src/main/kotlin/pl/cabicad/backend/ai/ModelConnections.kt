package pl.cabicad.backend.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component

/**
 * Where the requests of the assistants go – always OpenRouter. In and out in the Messages API format the assistants
 * build and read (`AssistantChatService`): OpenRouter's Anthropic format for the Claude models, its Chat Completions
 * for the others (translated by [ChatCompletionsFormat]).
 */
interface ModelConnection {
    val model: String

    /** One request; `betas` – the `anthropic-beta` header (ignored where there is no such thing). */
    fun create(body: Map<String, Any?>, betas: List<String> = emptyList()): JsonNode

    /** Tokens and cost of one answer. */
    fun usage(tree: JsonNode): PlanChatUsage
}

/**
 * OpenRouter's Anthropic Messages format (`/v1/messages`) – the Claude models: files in tool results, thinking blocks,
 * cache breakpoints stay as they are. Anthropic's own servers first (the thinking signatures are theirs).
 */
class OpenRouterMessagesConnection(
    private val client: OpenRouterClient,
    private val models: OpenRouterModels,
    private val apiKey: String,
    override val model: String,
    private val noDataCollection: Boolean,
) : ModelConnection {
    override fun create(body: Map<String, Any?>, betas: List<String>): JsonNode =
        client.messages(apiKey, clampMaxTokens(withoutBlocks(body, FOREIGN_TO_ANTHROPIC), models.find(model)) + ("provider" to providerPreferences(model, noDataCollection)), betas)

    override fun usage(tree: JsonNode) = openRouterUsage(tree, models.find(model)?.prices)
}

/** OpenRouter's Chat Completions (`/v1/chat/completions`) – the models that are not Claude. */
class OpenRouterChatConnection(
    private val client: OpenRouterClient,
    private val models: OpenRouterModels,
    private val mapper: ObjectMapper,
    private val apiKey: String,
    override val model: String,
    private val noDataCollection: Boolean,
) : ModelConnection {
    override fun create(body: Map<String, Any?>, betas: List<String>): JsonNode {
        val prefs = providerPreferences(model, noDataCollection)
        val request = ChatCompletionsFormat.request(clampMaxTokens(body, models.find(model)), mapper, if (prefs.isEmpty()) emptyMap() else mapOf("provider" to prefs))
        return ChatCompletionsFormat.response(client.chatCompletions(apiKey, request), mapper)
    }

    override fun usage(tree: JsonNode) = openRouterUsage(tree, models.find(model)?.prices)
}

/** Picks the connection for the settings (the chats) and for the screening of the files. */
@Component
class ModelConnections(
    private val openRouter: OpenRouterClient,
    private val models: OpenRouterModels,
    private val mapper: ObjectMapper,
) {
    fun forChat(config: AiSettingsService.AiConfig): ModelConnection = connect(config, config.model)

    /** The screening: Claude Haiku through OpenRouter (its Anthropic format – the JSON answer format). */
    fun forScreening(config: AiSettingsService.AiConfig): ModelConnection = connect(config, models.screeningModel())

    private fun connect(config: AiSettingsService.AiConfig, model: String): ModelConnection =
        if (model.startsWith("anthropic/")) OpenRouterMessagesConnection(openRouter, models, config.apiKey, model, config.noDataCollection)
        else OpenRouterChatConnection(openRouter, models, mapper, config.apiKey, model, config.noDataCollection)
}

/** Blocks of other models' formats that the Messages API does not take (the reasoning of a Chat Completions model). */
private val FOREIGN_TO_ANTHROPIC = setOf("reasoning")

@Suppress("UNCHECKED_CAST")
internal fun withoutBlocks(body: Map<String, Any?>, types: Set<String>): Map<String, Any?> {
    val messages = body["messages"] as? List<Map<String, Any?>> ?: return body
    if (messages.none { m -> (m["content"] as? List<*>)?.any { (it as? Map<*, *>)?.get("type") in types } == true }) return body
    return body + ("messages" to messages.map { m ->
        val content = m["content"] as? List<*> ?: return@map m
        val kept = content.filter { (it as? Map<*, *>)?.get("type") !in types }
        m + ("content" to kept.ifEmpty { listOf(mapOf("type" to "text", "text" to "(brak odpowiedzi)")) })
    })
}

/** `max_tokens` no higher than the model's limit of an answer (when OpenRouter gives one). */
private fun clampMaxTokens(body: Map<String, Any?>, model: OpenRouterModels.Model?): Map<String, Any?> {
    val limit = model?.maxOutput ?: return body
    val wanted = (body["max_tokens"] as? Number)?.toInt() ?: return body
    return if (wanted > limit) body + ("max_tokens" to limit) else body
}

/** OpenRouter's choice of the provider: Anthropic's own for Claude; only providers that keep no data when asked. */
internal fun providerPreferences(model: String, noDataCollection: Boolean): Map<String, Any?> = buildMap {
    if (model.startsWith("anthropic/")) {
        put("order", listOf("anthropic"))
        put("allow_fallbacks", true)
    }
    if (noDataCollection) put("data_collection", "deny")
}

/**
 * Tokens of an answer (the Messages API fields – also of a translated Chat Completions answer) and its cost: what
 * OpenRouter charged (`usage.cost`), split by the model's prices; from the prices alone when it is not given.
 */
internal fun openRouterUsage(tree: JsonNode, prices: OpenRouterModels.Prices?): PlanChatUsage {
    val u = tree.path("usage")
    val input = u.path("input_tokens").asInt(0)
    val output = u.path("output_tokens").asInt(0)
    val read = u.path("cache_read_input_tokens").asInt(0)
    val write = u.path("cache_creation_input_tokens").asInt(0)
    val m = 1_000_000.0
    val estimate = prices?.let { p -> ChatCost(input * p.input / m, write * (p.cacheWrite ?: p.input) / m, read * (p.cacheRead ?: p.input) / m, output * p.output / m) }
    val actual = u.path("cost").takeIf { it.isNumber }?.asDouble()
    val cost = when {
        actual != null && estimate != null && estimate.total > 0 -> (actual / estimate.total).let { k -> ChatCost(estimate.input * k, estimate.cacheWrite * k, estimate.cacheRead * k, estimate.output * k) }
        actual != null -> ChatCost(actual, 0.0, 0.0, 0.0)
        else -> estimate
    }
    return PlanChatUsage(input, output, read, write, cost)
}
