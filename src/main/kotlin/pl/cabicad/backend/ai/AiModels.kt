package pl.cabicad.backend.ai

/** Claude models to choose from for the assistants – all read PDFs and images and support strict tool use. */
object AiModels {
    const val DEFAULT = "claude-sonnet-5-5"

    /** The day the prices below were taken from https://platform.claude.com/docs/en/about-claude/pricing. */
    const val PRICES_AS_OF = "2026-12-08"

    /**
     * USD per million tokens: input (not cached), output (with the model's thinking), a cache write (5 minutes –
     * automatic caching), a cache read.
     */
    data class Rates(val input: Double, val output: Double, val cacheWrite: Double, val cacheRead: Double)

    /** Rates, and other rates for requests whose whole prompt (cached tokens included) is over `longContextAbove`. */
    data class Pricing(val base: Rates, val longContextAbove: Int? = null, val longContext: Rates? = null) {
        fun ratesFor(promptTokens: Int): Rates =
            if (longContextAbove != null && longContext != null && promptTokens > longContextAbove) longContext else base
    }

    val AVAILABLE = listOf(
        ModelOption("claude-sonnet-5-5", "Claude Sonnet 5.5", "Zalecany: dokładny i szybki", Pricing(Rates(2.0, 10.0, 2.5, 0.10))),
        ModelOption("claude-opus-5-5", "Claude Opus 5.5", "Najdokładniejszy przy trudnych rzutach, droższy", Pricing(Rates(4.0, 20.0, 5.0, 0.20))),
        ModelOption(
            "claude-haiku-5-5",
            "Claude Haiku 5.5",
            "Najtańszy i najszybszy, dla prostych opisów",
            Pricing(Rates(0.10, 0.50, 0.125, 0.01), longContextAbove = 100_000, longContext = Rates(0.50, 2.50, 0.625, 0.05)),
        ),
    )

    fun isKnown(id: String) = AVAILABLE.any { it.id == id }

    /** The prices of a model as the API names it (also a dated id like `claude-sonnet-5-5-20261001`), or null. */
    fun pricingOf(model: String): Pricing? = AVAILABLE.firstOrNull { model == it.id || model.startsWith("${it.id}-") }?.pricing

    data class ModelOption(val id: String, val name: String, val description: String, val pricing: Pricing)
}

/** An estimated cost in USD of the tokens of one or more API calls. */
data class ChatCost(val input: Double, val cacheWrite: Double, val cacheRead: Double, val output: Double) {
    val total: Double get() = input + cacheWrite + cacheRead + output

    operator fun plus(o: ChatCost) = ChatCost(input + o.input, cacheWrite + o.cacheWrite, cacheRead + o.cacheRead, output + o.output)

    companion object {
        /**
         * The cost of ONE API call (the long-context rates depend on the prompt of each request), or null for a
         * model without known prices.
         */
        fun of(model: String, input: Int, output: Int, cacheRead: Int, cacheWrite: Int): ChatCost? {
            val r = AiModels.pricingOf(model)?.ratesFor(input + cacheRead + cacheWrite) ?: return null
            val m = 1_000_000.0
            return ChatCost(input * r.input / m, cacheWrite * r.cacheWrite / m, cacheRead * r.cacheRead / m, output * r.output / m)
        }
    }
}
