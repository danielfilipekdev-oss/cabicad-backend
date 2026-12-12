package pl.cabicad.backend.ai

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `cabicad.ai.*` – the model APIs used by the AI features: the Claude API (Messages API, Anthropic directly) and
 * OpenRouter (any model, `openrouter.*`); `cabicad.data-dir` – where the encrypted API keys and the AI settings are kept.
 */
@ConfigurationProperties(prefix = "cabicad.ai")
data class AiProperties(
    /** Base URL of the Claude API (a mock server in tests). */
    val baseUrl: String = "https://api.anthropic.com",
    /** `anthropic-version` header. */
    val apiVersion: String = "2026-10-21",
    /** Timeout of one API call [s] – reading a large PDF and thinking (up to 16 000 tokens) take a while. */
    val timeoutSeconds: Long = 600,
    /** Model of the injection screening of attachments (fast and cheap) – Anthropic directly. */
    val screeningModel: String = "claude-haiku-5-5",
    /**
     * The AI endpoints (they spend the owner's API credits) answer only requests from this computer (loopback; the
     * Vite proxy in dev). Set to true when the backend runs on another machine behind your own access control.
     */
    val allowRemote: Boolean = false,
    val openrouter: OpenRouterProperties = OpenRouterProperties(),
)

/** `cabicad.ai.openrouter.*` – OpenRouter (https://openrouter.ai): one API key, models of many companies. */
data class OpenRouterProperties(
    /** Base URL; the paths are `/v1/models`, `/v1/key`, `/v1/messages`, `/v1/chat/completions` (a mock server in tests). */
    val baseUrl: String = "https://openrouter.ai/api",
    /** The injection screening of attachments through OpenRouter (Claude Haiku – the newest one listed if this one is not). */
    val screeningModel: String = "anthropic/claude-haiku-5.5",
    /** How long the list of models is kept [min] before it is fetched again. */
    val modelsTtlMinutes: Long = 60,
    /** Shown in the OpenRouter dashboard as the application making the requests (`X-Title`). */
    val appTitle: String = "CabiCAD",
)
