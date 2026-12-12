package pl.cabicad.backend

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// ---- swisskrono.com pages -----------------------------------------------------------------------------------------

/** A decor of a board model in one structure – a board of the catalog ("D2840" in "OW"). */
data class SwissKronoProduct(
    /** "D2840" */
    val decor: String,
    /** "DĄB KRÓLEWSKI" – as the site writes it. */
    val decorLabel: String,
    /** "OW" ("" – none given). */
    val structure: String,
    /** "ONE Wood" */
    val structureLabel: String,
    /** The rapport – the whole repeat of the decor's print (null – none: [fragmentImage]). */
    val rapportImage: String?,
    /** The rapport's real size [mm] – along the board (the image's height) × across ("1300 x 600 mm"); null – not given. */
    val rapportMm: Pair<Double, Double>?,
    /** A piece of the decor ("fragment dekoru ok. 500 x 500 mm"). */
    val fragmentImage: String?,
    val fragmentMm: Pair<Double, Double>?,
)

/** A board model's page: its decors × structures and the thicknesses it is made in (the same for all its decors). */
data class SwissKronoModel(val key: String, val name: String, val products: List<SwissKronoProduct>, val thicknesses: List<Double>)

/** The real size and the turn of a texture image. */
data class SwissKronoTexture(val rotate: Boolean, val widthMm: Double, val heightMm: Double)

/**
 * Reads the public, server-rendered pages of swisskrono.com: a collection's list of decors (links to the product
 * model's page – with their cHash, as the site gives them) and the model's page, whose `<product-model-detail>`
 * component holds every decor of the model at once (the `:products` JSON) and the formats / thicknesses (`:table`).
 */
object SwissKronoPages {
    private val CODE = Regex("^[A-Z0-9]{2,10}$")
    private val STRUCTURE = Regex("^[A-Z0-9]{1,10}$")
    private val SIZE = Regex("(\\d+(?:[.,]\\d+)?)\\s*[x×X]+\\s*(\\d+(?:[.,]\\d+)?)\\s*mm", RegexOption.IGNORE_CASE)
    private val FORMAT = Regex("\\d{3,4}\\s*[x×]\\s*\\d{3,4}\\s*[x×]\\s*([0-9.,/;\\s]+?)\\s*mm", RegexOption.IGNORE_CASE)
    /** Words of decors without a grain direction (concrete, stone, metal, textiles…) – the start of the word. */
    private val NON_DIRECTIONAL = listOf(
        "BETON", "KAMIE", "MARMUR", "TYTAN", "METAL", "FILC", "PŁÓTN", "WYDM", "KASKAD", "TERRAZZ", "KWARCYT", "TKAN",
        "GRANIT", "TRAWERTYN", "SKÓR", "ŁUPEK", "ŁUPK", "CERAMI", "RDZA", "ALUMIN", "STAL",
    )
    /** …and the whole word. */
    private val NON_DIRECTIONAL_WORDS = setOf("LEN", "LNIANY")
    /** Proportions of an image and of the size given count as the same within this. */
    private const val TOLERANCE = 0.12

    /** The links of a list of decors to the product model's pages (path + query, in the page's order, each once). */
    fun productLinks(html: String, pageUrl: String): List<String> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashSet<String>()
        for (el in doc.select("[data-href*=product=], a[href*=product=]")) {
            val href = el.attr("data-href").ifEmpty { el.attr("href") }
            val path = path(href, pageUrl) ?: continue
            if (!path.substringAfter('?', "").split('&').any { it.startsWith("product=") }) continue
            out += path
        }
        return out.toList()
    }

    /** The model of a product page (null – no model on the page). */
    fun model(html: String, mapper: ObjectMapper): SwissKronoModel? {
        val doc = Jsoup.parse(html)
        val el = doc.selectFirst("product-model-detail") ?: return null
        val list = json(el.attr(":products"), '[', ']', mapper) ?: return null
        if (!list.isArray) return null
        val model = json(el.attr(":product-model"), '{', '}', mapper)
        val products = LinkedHashMap<String, SwissKronoProduct>()
        for (node in list) {
            val decor = node.path("decorTop")
            val code = decor.text("key")?.uppercase() ?: continue
            if (!CODE.matches(code)) continue
            if (node.path("isProduct").let { it.isNumber && it.asInt() == 0 }) continue
            val structure = node.path("structureTop")
            val structureCode = structure.text("key")?.uppercase()?.takeIf { STRUCTURE.matches(it) } ?: ""
            val product = SwissKronoProduct(
                decor = code,
                decorLabel = (decor.text("label") ?: decor.text("localName") ?: code).replace(Regex("\\s+"), " "),
                structure = structureCode,
                structureLabel = structure.text("label")?.replace(Regex("\\s+"), " ") ?: structureCode,
                rapportImage = decor.text("rapportImage"),
                rapportMm = dimensions(node.text("realRapportDimensionsPictures")),
                fragmentImage = decor.text("image") ?: node.text("image"),
                fragmentMm = dimensions(decor.text("imagePublicName")),
            )
            products.putIfAbsent("$code ${product.structure}", product)
        }
        val first = list.firstOrNull()?.path("model")
        return SwissKronoModel(
            key = model?.text("identifier")?.substringBefore("::") ?: first?.text("key") ?: "",
            name = model?.text("modelName") ?: first?.text("modelName") ?: "",
            products = products.values.toList(),
            thicknesses = thicknesses(el.attr(":table"), mapper),
        )
    }

    /** "1300 x 600 mm" → 1300 to 600 (also "1300 xx 675 mm", "1740 x 1410mm"); null – no size. */
    fun dimensions(text: String?): Pair<Double, Double>? {
        val m = SIZE.find(text ?: return null) ?: return null
        val a = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val b = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: return null
        return if (a in 10.0..10_000.0 && b in 10.0..10_000.0) a to b else null
    }

    /** Woods (the "D…" decors) have a grain direction – unless concrete, stone, metal, textile…; plain colours (U…, K…) – not. */
    fun grain(code: String, label: String): Boolean {
        if (!code.startsWith("D")) return false
        val words = label.uppercase().split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
        return words.none { w -> w in NON_DIRECTIONAL_WORDS || NON_DIRECTIONAL.any { w.startsWith(it) } }
    }

    /** "DĄB HELSINKI (CARMEN)" → "Dąb Helsinki (Carmen)". */
    fun displayName(label: String): String {
        val lower = label.trim().lowercase()
        val out = StringBuilder(lower.length)
        var start = true
        for (c in lower) {
            out.append(if (start && c.isLetter()) c.uppercaseChar() else c)
            start = !c.isLetterOrDigit() && c != '\''
        }
        return out.toString()
    }

    /**
     * The real size of a texture image ([w] × [h] px): the rapport's "along × across" – along the board is the image's
     * height (a turned image – turned upright); no size – the longer side [defaultLongMm]; a size that does not fit the
     * image's proportions – its length, the width by the proportions.
     */
    fun texture(w: Int, h: Int, mm: Pair<Double, Double>?, defaultLongMm: Double): SwissKronoTexture {
        if (mm == null) {
            val long = defaultLongMm
            val short = long * minOf(w, h) / maxOf(w, h)
            return if (h >= w) SwissKronoTexture(false, round1(short), round1(long)) else SwissKronoTexture(false, round1(long), round1(short))
        }
        val (along, across) = mm
        val ratio = w.toDouble() / h
        return when {
            abs(ratio / (across / along) - 1) <= TOLERANCE -> SwissKronoTexture(false, round1(across), round1(along))
            // the image lies across: turned, along the board is its height again
            abs((1 / ratio) / (across / along) - 1) <= TOLERANCE -> SwissKronoTexture(true, round1(across), round1(along))
            else -> SwissKronoTexture(false, round1(along * ratio), round1(along))
        }
    }

    /** The thicknesses of the formats' rows of the `:table` ("2800 x 2070 x 10/12/15 mm"), all of them – standard and to order. */
    private fun thicknesses(raw: String, mapper: ObjectMapper): List<Double> {
        if (raw.isBlank()) return emptyList()
        val html = runCatching { mapper.readValue(raw, String::class.java) }.getOrNull() ?: raw
        val out = sortedSetOf<Double>()
        for (row in Jsoup.parse(html).select("tr")) {
            val cells = row.select("td, th")
            if (cells.size < 2 || !cells[0].text().contains("format", true)) continue
            val values = FORMAT.find(cells[1].text().replace(' ', ' '))?.groupValues?.get(1) ?: continue
            values.split('/', ';').mapNotNull { it.trim().replace(',', '.').toDoubleOrNull() }
                .filter { it > 0 && it < 100 }.forEach { out += (it * 10).roundToInt() / 10.0 }
        }
        return out.toList()
    }

    /** The JSON in a component's attribute – `createManyModels('product', [ … ])` → the array. */
    private fun json(raw: String, open: Char, close: Char, mapper: ObjectMapper): JsonNode? {
        val from = raw.indexOf(open)
        val to = raw.lastIndexOf(close)
        if (from < 0 || to <= from) return null
        return runCatching { mapper.readTree(raw.substring(from, to + 1)) }.getOrNull()
    }

    private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isTextual }?.asText()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun round1(value: Double) = (value * 10).roundToInt() / 10.0

    /** Path + query of a link on the page's site (null – another site). */
    private fun path(url: String, pageUrl: String): String? {
        val uri = runCatching { URI.create(url.trim()) }.getOrNull() ?: return null
        val host = runCatching { URI.create(pageUrl).host }.getOrNull()
        if (uri.host != null && host != null && uri.host.removePrefix("www.") != host.removePrefix("www.")) return null
        val path = uri.rawPath?.takeIf { it.startsWith("/") } ?: return null
        return path + (uri.rawQuery?.let { "?$it" } ?: "")
    }
}

// ---- the sync -----------------------------------------------------------------------------------------------------

/**
 * Keeps the Swiss Krono boards of the catalog up to date with swisskrono.com (the Polish site): a background job
 * like [EggerCatalogSync], within the site's robots.txt (Crawl-delay: 10 s between its pages). The collection's list of
 * decors ("Kolekcja One World") gives a link to the model's page – "Płyta wiórowa laminowana P2" – which holds all its
 * decors with their structures: a board per decor and structure ("swiss-krono-d2840-ow", laminated chipboard) with
 * the model's thicknesses (standard and to order). Grain direction – woods ("D…") unless concrete, stone, metal,
 * textile…; plain colours ("U…", "K…") – none. The texture – the decor's rapport (WebP from the site's image server)
 * with its real size from the page ("1300 x 600 mm" – along × across the board), else a piece of the decor
 * (≈ 500 × 500 mm). Swiss Krono's edge bands are not on the Polish site – the bands come from ostermann.eu ([bands]:
 * the Ostermann bands it recommends for each board, else a band in the board's decor "do dobrania"). Decors /
 * structures / thicknesses / bands gone are marked, not removed. The state – `<data-dir>/catalog-sync-swisskrono.json`
 * (+ `catalog-sync-swisskrono-bands.json` – when each board's Ostermann page was read).
 */
@Component
class SwissKronoCatalogSync(
    store: StoredBoardCatalogRepository,
    http: CatalogHttp,
    mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${cabicad.catalog.swisskrono-sync.enabled:true}") schedulerEnabled: Boolean,
    @Value("\${cabicad.catalog.swisskrono-sync.base-url:https://www.swisskrono.com}") baseUrl: String,
    @Value("\${cabicad.catalog.swisskrono-sync.collection-path:/pl-pl/produkty/produkty-meblowe/plyty-laminowane/kolekcja-one-world/}")
    private val collectionPath: String,
    @Value("\${cabicad.catalog.swisskrono-sync.image-hosts:proxy-tessa.swikr-web51.eimed-server.de}") imageHostList: String,
    @Value("\${cabicad.catalog.swisskrono-sync.request-delay-ms:1000}") private val requestDelayMs: Long,
    @Value("\${cabicad.catalog.swisskrono-sync.rapport-length-mm:1300}") private val rapportLengthMm: Double,
    @Value("\${cabicad.catalog.swisskrono-sync.bands-base-url:https://www.ostermann.eu}") bandsBaseUrl: String,
    @Value("\${cabicad.catalog.swisskrono-sync.bands-locale:pl_PL}") bandsLocale: String,
    @Value("\${cabicad.catalog.swisskrono-sync.bands-delay-ms:8000}") bandsDelayMs: Long,
    @Value("\${cabicad.catalog.swisskrono-sync.bands-refresh-days:30}") bandsRefreshDays: Long,
) : CatalogSyncJob(store, http, mapper, dataDir, "catalog-sync-swisskrono.json", schedulerEnabled, baseUrl) {
    override val sourceId = SOURCE_ID
    override val sourceName = BRAND
    override val schedulerEnv = "CABICAD_SWISSKRONO_SYNC"

    private val json = mapper
    /** The edge bands – from ostermann.eu (`bands-base-url` empty – none). */
    private val bandSync = OstermannBandSync(
        store, http, mapper, bandsBaseUrl, bandsLocale, bandsDelayMs, bandsRefreshDays,
        java.nio.file.Path.of(dataDir).toAbsolutePath().normalize().resolve("catalog-sync-swisskrono-bands.json"),
        BRAND, OSTERMANN_SLUG, SYNC_PREFIX,
    )
    /** The hosts the decor images may come from: the site and its image server. */
    private val imageHosts: Set<String> = (imageHostList.split(',', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() } + listOfNotNull(baseHost?.lowercase())).toSet()

    /** The job: every hour (the first check three minutes after the start – after Egger's and Kronospan's) – a sync when one is due. */
    @Scheduled(
        initialDelayString = "\${cabicad.catalog.swisskrono-sync.initial-delay-ms:180000}",
        fixedDelayString = "\${cabicad.catalog.swisskrono-sync.check-interval-ms:3600000}",
    )
    fun scheduled() = runIfDue()

    override fun syncSite(run: SyncCounts) {
        val robots = RobotsRules.parse(text("$base/robots.txt"))
        if (!robots.allowed(collectionPath)) throw SyncAbort("robots.txt serwisu nie pozwala na pobieranie listy dekorów.")
        // the site asks for 10 s between requests – its pages only (2–3 of them); the images – from the image server
        val delay = pageDelayMs(robots)
        fun page(path: String): String? {
            if (!robots.allowed(path)) return null
            checkInterrupted()
            pause(delay)
            return text(base + path)
        }

        progress = CatalogSyncProgress("products", 0, 0)
        val listing = page(collectionPath) ?: throw SyncAbort("Brak listy dekorów ($base$collectionPath).")
        val links = SwissKronoPages.productLinks(listing, base + collectionPath).filter { robots.allowed(it) }
        if (links.isEmpty()) throw SyncAbort("Nie znaleziono dekorów na $base$collectionPath – może zmieniła się budowa serwisu.")
        // one product's page has all the decors of the model; the next link when it cannot be read
        var model: SwissKronoModel? = null
        for (link in links.take(MAX_PRODUCT_PAGES)) {
            model = try {
                page(link)?.let { SwissKronoPages.model(it, json) }?.takeIf { it.products.isNotEmpty() }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                run.error("strona produktu: ${e.message ?: e.javaClass.simpleName}")
                null
            }
            if (model != null) break
        }
        model ?: throw SyncAbort("Nie udało się odczytać dekorów ze strony płyty – może zmieniła się budowa serwisu.")

        val decors = model.products.groupBy { it.decor }
        run.found = decors.size
        val known = store.syncedKeys(BOARD_PREFIX)
        val seen = HashSet<String>()
        var done = 0
        for ((code, products) in decors) {
            checkInterrupted()
            progress = CatalogSyncProgress("decors", done, decors.size)
            try {
                val items = products.map { item(it, model) }
                items.forEach { seen += it.syncKey }
                // the decor's image: again when it is new or no structure of the decor has a texture of it yet
                val source = products.firstOrNull { it.rapportImage != null } ?: products.first()
                val picture = (source.rapportImage ?: source.fragmentImage)?.takeIf { allowedImage(it) }
                val size = if (source.rapportImage != null) source.rapportMm else source.fragmentMm ?: (FRAGMENT_MM to FRAGMENT_MM)
                val stored = items.map { store.synced(it.syncKey)?.let { b -> b.remoteImage to b.textureFile } }
                val oldRemote = stored.firstNotNullOfOrNull { it?.first }
                var remote = picture
                var image: SyncedImage? = null
                // (a new structure of a known decor takes the texture of the others: applySynced)
                if (picture != null && stored.none { it != null && it.first == picture && it.second != null }) {
                    try {
                        image = texture(picture, size)
                        run.images++
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        remote = oldRemote // the next sync tries again
                        run.error("$code: obraz – ${e.message}")
                    }
                }
                run.count(store.applySynced(items.map { it.copy(remoteImage = remote) to image }))
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                run.failed++
                keepKnown(code, seen)
                run.error("$code: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                done++
            }
        }
        run.ok = goodEnough(run.failed, decors.size)
        if (!run.ok) {
            run.message = "Nie udało się zapisać ${run.failed} z ${decors.size} dekorów – nic nie oznaczono jako wycofane."
        } else if (known.size >= MIN_KNOWN && seen.count { it in known } < known.size / 2) {
            // half of the boards gone at once – rather a page cut short than the offer: nothing marked, another try in 6 h
            run.ok = false
            run.message = "Strona płyty podała tylko ${model.products.size} płyt (w katalogu ${known.size}) – nic nie oznaczono jako wycofane."
        } else {
            run.discontinued = store.markDiscontinued(SYNC_PREFIX, seen)
        }
        if (bandSync.enabled) bands(run, model)
    }

    /**
     * The edge bands of the boards – Swiss Krono's Polish site has none: the Ostermann bands ostermann.eu recommends for
     * each board, else a band in the board's decor "do dobrania" ([OstermannBandSync]).
     */
    private fun bands(run: SyncCounts, model: SwissKronoModel) {
        val boards = model.products.map { "${it.decor} ${it.structure}".trim() to item(it, model) }.distinctBy { it.first }
        bandSync.sync(run, boards, ::pause, ::checkInterrupted) { progress = it }
    }

    /** Between the site's pages: its robots.txt's Crawl-delay (10 s), at least `request-delay-ms`. */
    internal fun pageDelayMs(robots: RobotsRules) = max(requestDelayMs, robots.crawlDelayMs)

    /** The board of a decor in a structure: "swiss-krono-d2840-ow", laminated chipboard in the model's thicknesses. */
    internal fun item(p: SwissKronoProduct, model: SwissKronoModel): SyncedDecor {
        val seriesCode = if (p.structure.isEmpty()) p.decor else "${p.decor} ${p.structure}"
        val decorName = SwissKronoPages.displayName(p.decorLabel)
        val structure = p.structureLabel.trim()
        return SyncedDecor(
            syncKey = "$BOARD_PREFIX${if (p.structure.isEmpty()) p.decor else "${p.decor}_${p.structure}"}",
            brand = BRAND,
            type = "CHIPBOARD",
            seriesCode = seriesCode,
            name = if (structure.isEmpty() || structure.equals(p.structure, true)) decorName else "$decorName ($structure)",
            grainMatters = SwissKronoPages.grain(p.decor, p.decorLabel),
            remoteImage = p.rapportImage ?: p.fragmentImage,
            source = SOURCE,
            thicknesses = model.thicknesses.ifEmpty { null },
            board = true,
            band = false,
            id = store.slug("$BRAND-$seriesCode"),
        )
    }

    /** A decor that could not be saved: what the catalog has of it stays as it is (not marked as withdrawn). */
    private fun keepKnown(code: String, seen: MutableSet<String>) {
        seen += store.syncedKeys(SYNC_PREFIX).filter { it.substringAfterLast(':').substringBefore('_').equals(code, true) }
    }

    /** The texture: the image (WebP / JPG / PNG) with its real size ([SwissKronoPages.texture]), along the board upright. */
    private fun texture(url: String, mm: Pair<Double, Double>?): SyncedImage {
        pause(requestDelayMs)
        val bytes = http.get(url) ?: throw CatalogHttpException("nie ma obrazu")
        val (w, h) = TextureImages.dimensions(bytes) ?: throw CatalogHttpException("to nie jest obraz")
        val size = SwissKronoPages.texture(w, h, mm, rapportLengthMm)
        val image = TextureImages.prepare(bytes, size.rotate, StoredBoardCatalogRepository.MAX_SIDE)
        return SyncedImage(TextureImages.jpeg(image), TextureSize(size.widthMm, size.heightMm), TextureImages.averageColor(image))
    }

    private fun allowedImage(url: String): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme in setOf("http", "https") && uri.host?.lowercase() in imageHosts
    }

    companion object {
        const val SOURCE_ID = "swisskrono"
        const val SYNC_PREFIX = "swisskrono:"
        const val BRAND = "Swiss Krono"
        const val SOURCE = "swisskrono.com – synchronizacja"
        /** The boards' sync keys: "swisskrono:pb:D2840_OW" (the bands in the decor: "swisskrono:band:decor:K101_SE"). */
        const val BOARD_PREFIX = "${SYNC_PREFIX}pb:"
        /** Ostermann's addresses of Swiss Krono boards: "/pl_PL/product/swiss-krono-d4430-ov-oak-white". */
        private const val OSTERMANN_SLUG = "swiss-krono"
        /** Product pages tried at most when one cannot be read. */
        private const val MAX_PRODUCT_PAGES = 3
        /** "fragment dekoru ok. 500 x 500 mm" – when the page does not say. */
        private const val FRAGMENT_MM = 500.0
        /** From this many boards in the catalog a sync that finds less than half of them marks nothing. */
        private const val MIN_KNOWN = 20
    }
}
