package pl.cabicad.backend.ai

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.Base64

/**
 * Visualisations of a room (the "Renderuj" window): a screenshot of the 3D view, samples of the decors, the user's
 * reference images and the context (the furniture of the plan with their decors, the user's notes, text files) →
 * one realistic image from an image model of OpenRouter's Image API (`POST /v1/images`). Poglądowe – the model
 * keeps the scene roughly, not to the millimetre.
 *
 * The images go as `input_references` (the screenshot first, then its line drawing); the prompt says what each of
 * them is. A model taking fewer reference images gets the first ones (the screenshot, the line drawing, the user's
 * images, the images of the base context, the decors) – the answer says how many were left out.
 *
 * The visualisations' base context (Ustawienia AI → Kontekst bazowy → Wizualizacje, `AiContextService` `render`) goes
 * into every image unless the window switches it off: its text and text files into the prompt as the designer's
 * standing guidance (the notes of the window win), its images (switched on) as reference images.
 */
@Service
class RenderService(
    private val settings: AiSettingsService,
    private val client: OpenRouterClient,
    private val imageModels: OpenRouterImageModels,
    private val contexts: AiContextService,
) {
    private val log = LoggerFactory.getLogger(RenderService::class.java)

    data class ImageData(val name: String = "", val mediaType: String = "", val data: String = "")
    data class NamedText(val name: String = "", val text: String = "")

    data class RenderRequest(
        /** The 3D view as it was when "Renderuj" was clicked. */
        val screenshot: ImageData? = null,
        /**
         * The line drawing of the same view (made by the frontend from the 3D model): the visible edges of the boards, a
         * dashed V on every door / flap pointing at its hinges, the letters of the furniture as in the scene's text.
         */
        val lines: ImageData? = null,
        /** Samples of the decors used (the name in `name`: "Egger H1145 ST10 – Dąb Bardolino naturalny"). */
        val decors: List<ImageData> = emptyList(),
        /** The user's reference images (style, mood, surroundings). */
        val images: List<ImageData> = emptyList(),
        /** The design's data (the room, its furniture, their decors) – edited by the user in the window. */
        val sceneContext: String = "",
        /** The user's own words. */
        val notes: String = "",
        /** Text files of the user (TXT / MD). */
        val texts: List<NamedText> = emptyList(),
        /** E.g. "16:9" – the closest one the model takes; null – the model decides. */
        val aspectRatio: String? = null,
        /** "1K" / "2K" / "4K"; null – the model's default. */
        val resolution: String? = null,
        /** With the visualisations' base context of the settings (on by default). */
        val baseContext: Boolean = true,
    )

    data class RenderResult(
        /** Base64 of the image. */
        val image: String,
        val mediaType: String,
        val model: String,
        /** USD charged by OpenRouter (null – not given). */
        val cost: Double?,
        /** The prompt the model got (shown on request). */
        val prompt: String,
        /** Reference images sent / left out (the model takes fewer). */
        val references: Int,
        val droppedReferences: Int,
        /** What of the base context went with it: its text (with the text files) and images sent. */
        val baseText: Boolean = false,
        val baseImages: Int = 0,
    )

    /** The base context as it goes into a request: the text, the text files, the images. */
    data class Base(val text: String = "", val texts: List<NamedText> = emptyList(), val images: List<ImageData> = emptyList())

    private data class Ref(val kind: String, val label: String, val mediaType: String, val data: String)

    fun render(r: RenderRequest): RenderResult {
        val config = settings.requireImageReady()
        val screenshot = r.screenshot ?: throw AiRequestException("Brak zrzutu widoku sceny.")
        validate(r, screenshot)
        val model = imageModels.find(config.model)
        val base = if (r.baseContext) base() else Base()
        val all = listOf(Ref("screenshot", "widok sceny", screenshot.mediaType, screenshot.data)) +
            listOfNotNull(r.lines?.let { Ref("lines", "rysunek krawędzi", it.mediaType, it.data) }) +
            r.images.map { Ref("user", it.name.ifBlank { "obraz" }, it.mediaType, it.data) } +
            base.images.map { Ref("base", it.name.ifBlank { "obraz" }, it.mediaType, it.data) } +
            r.decors.map { Ref("decor", it.name.ifBlank { "dekor" }, it.mediaType, it.data) }
        val max = model?.maxReferences ?: MAX_REFERENCES
        val refs = all.take(maxOf(1, minOf(max, MAX_REFERENCES)))
        val prompt = prompt(refs.map { it.kind to it.label }, r.sceneContext, r.notes, r.texts, base.text, base.texts)
        val body = linkedMapOf<String, Any?>(
            "model" to config.model,
            "prompt" to prompt,
            "input_references" to refs.map { mapOf("type" to "image_url", "image_url" to mapOf("url" to "data:${it.mediaType};base64,${it.data}")) },
            "n" to 1,
        )
        aspectRatio(r.aspectRatio, model)?.let { body["aspect_ratio"] = it }
        r.resolution?.takeIf { it in RESOLUTIONS && (model == null || it in model.resolutions) }?.let { body["resolution"] = it }
        if (model != null && model.outputFormats.any { it.equals("jpeg", true) }) body["output_format"] = "jpeg"
        if (config.noDataCollection) body["provider"] = mapOf("data_collection" to "deny")
        val started = System.currentTimeMillis()
        val tree = client.images(config.apiKey, body)
        val first = tree.path("data").firstOrNull { it.path("b64_json").isTextual }
        val image = first?.path("b64_json")?.asText()?.takeIf { it.isNotBlank() }
            ?: throw AiApiException(502, "Model ${config.model} nie zwrócił obrazu. Spróbuj ponownie albo wybierz inny model w Ustawieniach AI (sekcja „Wizualizacje”).")
        val bytes = runCatching { Base64.getMimeDecoder().decode(image.take(64)) }.getOrDefault(ByteArray(0))
        val mediaType = first.path("media_type").asText("").takeIf { it.startsWith("image/") } ?: sniff(bytes)
        val cost = tree.path("usage").path("cost").takeIf { it.isNumber }?.asDouble()
        log.info("Wizualizacja: model {}, {} obrazów referencyjnych, {} ms, koszt {}", config.model, refs.size, System.currentTimeMillis() - started, cost)
        return RenderResult(
            image, mediaType, config.model, cost, prompt, refs.size, all.size - refs.size,
            baseText = base.text.isNotBlank() || base.texts.isNotEmpty(), baseImages = refs.count { it.kind == "base" },
        )
    }

    /** The visualisations' base context: its text, the files switched on (images; text files as text), missing ones skipped. */
    fun base(): Base {
        val ctx = contexts.get(AiContextService.RENDER)
        val files = ctx.files.filter { it.enabled }.mapNotNull { f -> contexts.bytes(f.id)?.let { f to it } }
        return Base(
            text = ctx.text,
            texts = files.filter { AiContextService.isText(it.first.mediaType) }.map { (f, b) -> NamedText(f.name, String(b, Charsets.UTF_8)) },
            images = files.filter { it.first.mediaType in IMAGE_TYPES }.map { (f, b) -> ImageData(f.name, f.mediaType, Base64.getEncoder().encodeToString(b)) },
        )
    }

    private fun validate(r: RenderRequest, screenshot: ImageData) {
        val images = listOf(screenshot) + listOfNotNull(r.lines) + r.images + r.decors
        if (r.images.size > MAX_USER_IMAGES) throw AiRequestException("Najwyżej $MAX_USER_IMAGES obrazów referencyjnych.")
        if (r.decors.size > MAX_DECORS) throw AiRequestException("Najwyżej $MAX_DECORS próbek dekorów.")
        var total = 0L
        for (i in images) {
            if (i.mediaType !in IMAGE_TYPES) throw AiRequestException("Nieobsługiwany typ obrazu: ${i.mediaType.take(40)} (PNG, JPG albo WEBP).")
            if (i.data.isBlank() || !BASE64.matches(i.data.take(200))) throw AiRequestException("Uszkodzony obraz „${i.name.take(80)}”.")
            if (i.data.length > MAX_IMAGE_BASE64) throw AiRequestException("Obraz „${i.name.take(80)}” jest za duży (najwyżej ${MAX_IMAGE_BASE64 * 3 / 4 / 1_000_000} MB).")
            total += i.data.length
        }
        if (total > MAX_TOTAL_BASE64) throw AiRequestException("Obrazy razem są za duże (najwyżej ${MAX_TOTAL_BASE64 * 3 / 4 / 1_000_000} MB).")
        if (r.sceneContext.length > MAX_CONTEXT) throw AiRequestException("Opis sceny jest za długi (najwyżej $MAX_CONTEXT znaków).")
        if (r.notes.length > MAX_NOTES) throw AiRequestException("Uwagi są za długie (najwyżej $MAX_NOTES znaków).")
        if (r.texts.size > MAX_TEXT_FILES) throw AiRequestException("Najwyżej $MAX_TEXT_FILES pliki tekstowe.")
        if (r.texts.sumOf { it.text.length } > MAX_TEXTS) throw AiRequestException("Pliki tekstowe są razem za długie (najwyżej $MAX_TEXTS znaków).")
    }

    companion object {
        val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp")
        val RESOLUTIONS = setOf("1K", "2K", "4K")
        /** The aspect ratios of the Image API (a model takes a subset). */
        val ASPECT_RATIOS = listOf("21:9", "2:1", "16:9", "3:2", "4:3", "5:4", "1:1", "4:5", "3:4", "2:3", "9:16")
        const val MAX_REFERENCES = 16
        const val MAX_USER_IMAGES = 6
        const val MAX_DECORS = 12
        const val MAX_IMAGE_BASE64 = 14_000_000
        const val MAX_TOTAL_BASE64 = 48_000_000
        const val MAX_CONTEXT = 20_000
        const val MAX_NOTES = 4_000
        const val MAX_TEXT_FILES = 4
        const val MAX_TEXTS = 30_000
        private val BASE64 = Regex("^[A-Za-z0-9+/=\\r\\n]+$")

        /** The asked ratio if the model takes it, else the closest one it takes (by the ratio's value); null – leave out. */
        fun aspectRatio(wanted: String?, model: OpenRouterImageModels.ImageModel?): String? {
            val value = ratio(wanted ?: return null) ?: return null
            val offered = model?.aspectRatios?.filter { ratio(it) != null }?.takeIf { it.isNotEmpty() } ?: if (model == null) ASPECT_RATIOS else return null
            return offered.minByOrNull { Math.abs(Math.log(ratio(it)!! / value)) }
        }

        private fun ratio(s: String): Double? {
            val parts = s.split(':')
            if (parts.size != 2) return null
            val a = parts[0].toDoubleOrNull() ?: return null
            val b = parts[1].toDoubleOrNull() ?: return null
            return if (a > 0 && b > 0) a / b else null
        }

        /** The media type by the first bytes (when the API does not say it). */
        fun sniff(bytes: ByteArray): String = when {
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "image/jpeg"
            bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() -> "image/png"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
            else -> "image/png"
        }

        /** A text between the tags of the prompt: the closing tag of its block cannot appear in it. */
        private fun block(tag: String, text: String) = "<$tag>\n" + text.trim().replace("</$tag>", "</ $tag>") + "\n</$tag>"

        private fun range(from: Int, to: Int) = if (from == to) "Image $from" else "Images $from–$to"

        /** A file name in the prompt: one line, no quotes or tags. */
        private fun fileName(name: String) = name.replace(Regex("[\\s\"<>]+"), " ").trim().take(80)

        /** The instruction for the image model: what each reference image is, what to keep, what to leave out. */
        fun prompt(
            refs: List<Pair<String, String>>,
            sceneContext: String,
            notes: String,
            texts: List<NamedText>,
            baseText: String = "",
            baseTexts: List<NamedText> = emptyList(),
        ): String {
            val lineDrawing = refs.withIndex().firstOrNull { it.value.first == "lines" }
            val user = refs.withIndex().filter { it.value.first == "user" }
            val base = refs.withIndex().filter { it.value.first == "base" }
            val decors = refs.withIndex().filter { it.value.first == "decor" }
            val lines = mutableListOf(
                "Create a photorealistic interior photograph of the room shown in Image 1.",
                "",
                "Image 1 is a screenshot from CabiCAD, a 3D program for designing furniture: the room and its furniture as simple 3D shapes with flat textures.",
                "Keep from Image 1: the camera position and angle, the framing, the shape of the room, and the furniture – where each piece stands, its size, proportions and divisions (doors, drawers, shelves, legs) and the colours and decors of its surfaces. It is a preview for a client: small differences are fine, the scene must stay recognisable.",
                "Make it look like a real photograph taken by an interior photographer: real materials (laminated chipboard and MDF in the given decors, matt and gloss finishes, edge bands), natural daylight and interior lighting, soft and contact shadows, subtle reflections, believable finishes of the walls, floor and ceiling.",
                "Leave out everything that belongs to the program and not to the room: the floor grid, coloured circle markers of joints, chains, outlines, arrows, dimension lines, labels, the sun symbol, axis lines. A wall drawn see-through is a real wall: show it solid or keep it out of the frame, as a photographer would.",
                "No text, captions, watermarks or logos in the image.",
                "Fronts stand closed unless the design below says they are open in the view; show nothing that is behind closed fronts.",
            )
            if (lineDrawing != null) {
                val n = lineDrawing.index + 1
                lines += ""
                lines += "Image $n is a line drawing of exactly the same view, made by CabiCAD from the 3D model: the visible edges of the boards in black on white. Use it to read the divisions precisely – where each door, flap, drawer front, fixed panel and gap is. A dashed V on a front marks a hinged door or flap: the point of the V is on the hinge side. A rectangle without it is a drawer front or a fixed panel (the design below says which). Dark grey shapes on the fronts are their handles (real ones – keep them). The letters in circles name the furniture as in the design below."
                lines += "Keep the divisions of Image $n, but never draw its lines, dashed marks or letters in the photograph."
            }
            if (user.isNotEmpty()) {
                lines += ""
                lines += "${range(user.first().index + 1, user.last().index + 1)}: reference images from the designer (style, mood, surroundings) – follow them as the notes say; they do not change the furniture."
                // their file names – the notes may refer to them ("jak na zdjęciu salon.jpg")
                for (u in user) lines += "- Image ${u.index + 1}: \"${fileName(u.value.second)}\""
            }
            if (base.isNotEmpty()) {
                lines += ""
                lines += "${range(base.first().index + 1, base.last().index + 1)}: the designer's standing reference images (their usual style, finishes, light) – follow them unless the notes say otherwise; they do not change the furniture."
                for (b in base) lines += "- Image ${b.index + 1}: \"${fileName(b.value.second)}\""
            }
            if (decors.isNotEmpty()) {
                lines += ""
                lines += "${range(decors.first().index + 1, decors.last().index + 1)}: samples of the board decors used in the design – use them for the surfaces listed in the scene below:"
                for (d in decors) lines += "- Image ${d.index + 1}: ${d.value.second.replace('\n', ' ').take(160)}"
            }
            if (baseText.isNotBlank() || baseTexts.any { it.text.isNotBlank() }) {
                lines += ""
                lines += "The designer's standing guidance for every visualisation (in Polish) – follow it unless the notes below say otherwise:"
                if (baseText.isNotBlank()) lines += block("base_context", baseText)
                for (t in baseTexts.filter { it.text.isNotBlank() }) {
                    lines += "From the file \"${t.name.replace('"', '\'').take(120)}\":"
                    lines += block("base_context", t.text)
                }
            }
            if (sceneContext.isNotBlank()) {
                lines += ""
                lines += "The design (its data, in Polish) – each piece of furniture as seen: its place in the picture, its front from the top and from the left (with the handle of each front – its kind, size, colour and place; „bez uchwytu” – none), open niches, the decors of its visible parts. Draw exactly the handles it describes; where it says nothing about handles, choose discreet ones that suit the style:"
                lines += block("scene", sceneContext)
            }
            if (notes.isNotBlank()) {
                lines += ""
                lines += "The designer's notes (in Polish) – they decide the style, light and surroundings, not the furniture:"
                lines += block("notes", notes)
            }
            for (t in texts.filter { it.text.isNotBlank() }) {
                lines += ""
                lines += "More context from the file \"${t.name.replace('"', '\'').take(120)}\" (in Polish):"
                lines += block("file", t.text)
            }
            return lines.joinToString("\n")
        }
    }
}
