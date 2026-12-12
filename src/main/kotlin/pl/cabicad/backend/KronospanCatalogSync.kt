package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---- kronospan.com pages ------------------------------------------------------------------------------------------

/** A decor on a product's list of decors: its code ("K688"), the path of its page and the tile's title ("K688 PW Natural Canella Oak"). */
data class KronospanListed(val code: String, val path: String, val title: String)

/**
 * One product of a decor page (the "Produkty" tab): the product's number on the site (the end of its link –
 * 1 chipboard, 2 MDF, 13 HDF, 15 edge bands), the decor's textures in it ("PD", "PE"), the thicknesses offered (columns
 * with any availability mark) and the rows offered – formats ("2800x2070") or, for edge bands, roll widths ("23").
 */
data class KronospanProduct(val id: Int, val textures: List<String>, val thicknesses: List<Double>, val rows: List<String>)

/** What a decor page of kronospan.com says about the decor. */
data class KronospanDecor(
    /** "K688" */
    val code: String,
    /** "Natural Canella Oak" */
    val name: String,
    /** The decor types ("Rodzaj wzoru") that are patterns, not colours: "Dąb", "Beton", "Inne". */
    val patterns: List<String>,
    val grainMatters: Boolean,
    /** The decor's image (the zoom of the main image, 960 px). */
    val image: String?,
    val products: List<KronospanProduct>,
    /** Links of the decor's products: number → path (their pages list the decors of the product). */
    val productPages: Map<Int, String>,
)

/** Reads the public, server-rendered pages of kronospan.com: the HTML sitemap, the products' lists of decors, the decor pages. */
object KronospanPages {
    /** Kronospan's products CabiCAD takes – their number on the site → the board type. */
    val BOARD_PRODUCTS = linkedMapOf(1 to "CHIPBOARD", 2 to "MDF", 13 to "HDF")
    /** Kronospan's edge bands ("Okleiny krawędzi"). */
    const val EDGING = 15
    private val PRODUCT_ID = Regex("-(\\d+)/?$")
    private val TEXTURE = Regex("^[A-Z0-9]{1,4}$")
    private val MARKS = Regex("[\\u25CF\\u25CB\\u25A0\\u25AA\\u2022]") // ● ○ ■ ▪ •
    /** Patterns without a grain direction (the rest – woods and "Inne", mostly woods too – have one). */
    private val NON_DIRECTIONAL = listOf("beton", "kamie", "marmur", "metal", "tkanin", "tekstyl", "unikolor", "jednolit", "ceramik", "łupek", "granit", "terrazzo", "skór", "fantazj", "abstrak")

    /** Product number → path of its page, from links to products of Kronodesign (the sitemap, a decor page). */
    fun productLinks(html: String, pageUrl: String): Map<Int, String> {
        val doc = Jsoup.parse(html, pageUrl)
        val out = LinkedHashMap<Int, String>()
        for (a in doc.select("a[href*=/products/view/kronodesign/]")) {
            val path = path(a.absUrl("href"), pageUrl) ?: continue
            val id = PRODUCT_ID.find(path.substringBefore('?'))?.groupValues?.get(1)?.toIntOrNull() ?: continue
            out.putIfAbsent(id, path)
        }
        return out
    }

    /** The decors on a product's page (one per code – a decor is listed once per collection). */
    fun listing(html: String, pageUrl: String, locale: String): List<KronospanListed> {
        val doc = Jsoup.parse(html, pageUrl)
        val tiles = doc.select("a.prod_sim_deco[href*=/decors/view/]").ifEmpty { doc.select("a[title][href*=/decors/view/]") }
        val out = LinkedHashMap<String, KronospanListed>()
        for (a in tiles) {
            val path = path(a.absUrl("href"), pageUrl)?.substringBefore('?') ?: continue
            if (!path.startsWith("/$locale/decors/view/")) continue
            val code = path.trimEnd('/').substringAfterLast('/').uppercase()
            if (!Regex("^[A-Z0-9]{2,8}$").matches(code)) continue
            out.putIfAbsent(code, KronospanListed(code, path, a.attr("title").trim()))
        }
        return out.values.toList()
    }

    /** The decor of a page (null – not a decor page: no title). */
    fun decor(html: String, code: String, pageUrl: String): KronospanDecor? {
        val doc = Jsoup.parse(html, pageUrl)
        val title = doc.selectFirst("h2.deco-title")?.text()?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val name = if (title.uppercase().startsWith("$code ")) title.substring(code.length).trim() else title
        // "Rodzaj wzoru": colours (mr=210-…) and patterns (mr=213-…)
        val patterns = doc.select(".deco-specs a[href*=\"mr=213-\"]").map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val image = (doc.selectFirst(".main_image .add-prod-btn[href]")?.absUrl("href")
            ?: doc.selectFirst(".main_image .zoom-gallery img[src]")?.absUrl("src"))?.takeIf { it.isNotEmpty() }
        val products = LinkedHashMap<Int, KronospanProduct>()
        val pages = LinkedHashMap<Int, String>()
        for (row in doc.select("#menu0 .product-options-deco").ifEmpty { doc.select(".product-options-deco") }) {
            val link = row.selectFirst(".deco-prod-title a[href]") ?: continue
            val path = path(link.absUrl("href"), pageUrl) ?: continue
            val id = PRODUCT_ID.find(path.substringBefore('?'))?.groupValues?.get(1)?.toIntOrNull() ?: continue
            pages.putIfAbsent(id, path)
            if (id in products) continue
            val textures = row.select(".deco-prod-name span").flatMap { it.text().split(';', ' ', ',') }
                .map { it.trim().uppercase() }.filter { TEXTURE.matches(it) }.distinct()
            val (thicknesses, rows) = table(row.selectFirst(".spec-table table"))
            products[id] = KronospanProduct(id, textures, thicknesses, rows)
        }
        return KronospanDecor(code, name, patterns, grain(patterns), image, products.values.toList(), pages)
    }

    /** Woods have a grain direction; plain colours (no pattern), concrete, stone, metal… – not. */
    fun grain(patterns: List<String>): Boolean = patterns.any { p -> NON_DIRECTIONAL.none { p.lowercase().contains(it) } }

    /** The thicknesses (columns) and the rows (formats / widths) with any availability mark of a product's table. */
    private fun table(table: Element?): Pair<List<Double>, List<String>> {
        table ?: return emptyList<Double>() to emptyList()
        val header = table.select("tr").firstOrNull { it.selectFirst("td.top-th, th.top-th") != null } ?: return emptyList<Double>() to emptyList()
        val columns = header.select("td.top-th, th.top-th").map { cell -> cell.text().split('/').mapNotNull { number(it) } }
        val used = BooleanArray(columns.size)
        val rows = mutableListOf<String>()
        for (tr in table.select("tr")) {
            if (tr === header) continue
            val first = tr.selectFirst("td.left-th") ?: continue
            val label = first.text().replace(' ', ' ').trim()
            if (label.isEmpty() || label.startsWith("Format", true)) continue
            val cells = tr.select("td").drop(1)
            var any = false
            cells.forEachIndexed { i, td ->
                if (i < used.size && MARKS.containsMatchIn(td.text())) {
                    used[i] = true
                    any = true
                }
            }
            if (any) rows += label
        }
        val thicknesses = columns.filterIndexed { i, _ -> used[i] }.flatten().map { (it * 10).roundToInt() / 10.0 }.distinct().sorted()
        return thicknesses to rows
    }

    private fun number(text: String) = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it > 0 && it < 1000 }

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
 * Keeps the Kronospan boards and edge bands of the catalog up to date with kronospan.com (Kronodesign, the Polish
 * site `pl_PL` – its availability): a background job like [EggerCatalogSync] (robots.txt, one request every
 * `request-delay-ms`). From the HTML sitemap the products' pages (edge bands 15, HDF 13; chipboard 1 and MDF 2 –
 * linked from a decor page), from their lists the decors, from every decor page what it is made as: a board per
 * product and texture ("kronospan-k688-pw" chipboard, "kronospan-mdf-k688-pw", "kronospan-hdf-k164-pe") with the
 * thicknesses offered, an edge band per texture ("kronospan-band-k688-pw") with its thicknesses and roll widths,
 * matched to the boards of its decor (the same texture first). Grain direction – from the decor type (woods: yes).
 * The texture – the decor's image (960 × 1440 px); Kronospan does not say what real size it shows – taken as
 * `texture-width-mm` wide. Decors / products / thicknesses gone from the site are marked, not removed.
 * The state – `<data-dir>/catalog-sync-kronospan.json`.
 */
@Component
class KronospanCatalogSync(
    store: StoredBoardCatalogRepository,
    http: CatalogHttp,
    mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${cabicad.catalog.kronospan-sync.enabled:true}") schedulerEnabled: Boolean,
    @Value("\${cabicad.catalog.kronospan-sync.base-url:https://kronospan.com}") baseUrl: String,
    @Value("\${cabicad.catalog.kronospan-sync.locale:pl_PL}") private val locale: String,
    @Value("\${cabicad.catalog.kronospan-sync.request-delay-ms:1000}") private val requestDelayMs: Long,
    @Value("\${cabicad.catalog.kronospan-sync.texture-width-mm:1200}") private val textureWidthMm: Double,
) : CatalogSyncJob(store, http, mapper, dataDir, "catalog-sync-kronospan.json", schedulerEnabled, baseUrl) {
    override val sourceId = SOURCE_ID
    override val sourceName = BRAND
    override val schedulerEnv = "CABICAD_KRONOSPAN_SYNC"

    /** The job: every hour (the first check two minutes after the start – after Egger's) – a sync when one is due. */
    @Scheduled(
        initialDelayString = "\${cabicad.catalog.kronospan-sync.initial-delay-ms:120000}",
        fixedDelayString = "\${cabicad.catalog.kronospan-sync.check-interval-ms:3600000}",
    )
    fun scheduled() = runIfDue()

    override fun syncSite(run: SyncCounts) {
        val root = "/$locale/"
        val robots = RobotsRules.parse(text("$base/robots.txt"))
        if (!robots.allowed("${root}decors/view/") || !robots.allowed("${root}products/view/") || !robots.allowed("${root}sitemap/")) {
            throw SyncAbort("robots.txt serwisu nie pozwala na pobieranie dekorów.")
        }
        val delay = max(requestDelayMs, robots.crawlDelayMs)
        fun page(path: String): String? {
            if (!robots.allowed(path)) return null
            checkInterrupted()
            pause(delay)
            return text(base + path)
        }

        // the products' pages: from the sitemap, the rest from a decor page
        progress = CatalogSyncProgress("products", 0, 0)
        val sitemapPath = "${root}sitemap/"
        val sitemap = page(sitemapPath) ?: throw SyncAbort("Brak mapy strony ($base$sitemapPath).")
        val products = LinkedHashMap(KronospanPages.productLinks(sitemap, base + sitemapPath).filterValues { it.startsWith(root) })
        val decors = LinkedHashMap<String, KronospanListed>()
        val parsed = HashMap<String, KronospanDecor?>() // decor pages read while looking for the products' pages
        val wanted = KronospanPages.BOARD_PRODUCTS.keys + KronospanPages.EDGING
        val listed = HashSet<Int>()
        fun list(id: Int) {
            val path = products[id] ?: return
            if (!listed.add(id)) return
            val html = page(path) ?: return
            KronospanPages.listing(html, base + path, locale).forEach { decors.putIfAbsent(it.code, it) }
        }
        products.keys.filter { it in wanted }.forEach { list(it) }
        var tries = 0
        while (KronospanPages.BOARD_PRODUCTS.keys.any { it !in products } && tries < MAX_DISCOVERY) {
            val next = decors.values.firstOrNull { it.code !in parsed } ?: break
            tries++
            parsed[next.code] = try {
                page(next.path)?.let { KronospanPages.decor(it, next.code, base + next.path) }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                null // counted with the decors below
            }
            parsed[next.code]?.productPages?.forEach { (id, path) -> if (path.startsWith(root)) products.putIfAbsent(id, path) }
            KronospanPages.BOARD_PRODUCTS.keys.forEach { list(it) }
        }
        if (KronospanPages.BOARD_PRODUCTS.keys.none { it in listed } || decors.isEmpty()) {
            throw SyncAbort("Nie znaleziono list dekorów płyt na $base$root – może zmieniła się budowa serwisu.")
        }
        run.found = decors.size

        val seen = HashSet<String>()
        val seenBands = HashSet<String>()
        var done = 0
        for (listedDecor in decors.values) {
            checkInterrupted()
            progress = CatalogSyncProgress("decors", done, decors.size)
            val code = listedDecor.code
            try {
                val decor = if (code in parsed) parsed[code] else page(listedDecor.path)?.let { KronospanPages.decor(it, code, base + listedDecor.path) }
                if (decor == null) {
                    run.failed++
                    keepKnown(code, seen, seenBands)
                    run.error("$code: nie da się odczytać strony dekoru")
                    continue
                }
                val items = items(decor)
                if (items.isEmpty()) {
                    run.skipped++
                    continue
                }
                items.filter { it.board }.forEach { seen += it.syncKey }
                items.filter { it.band }.forEach { seenBands += it.syncKey }
                // the decor's image: again when it is new or an item of the decor has no texture yet
                val picture = decor.image?.takeIf { allowedImage(it) }
                val stored = items.map { store.synced(it.syncKey)?.let { b -> b.remoteImage to b.textureFile } ?: store.syncedBand(it.syncKey)?.let { b -> b.remoteImage to b.textureFile } }
                val oldRemote = stored.firstNotNullOfOrNull { it?.first }
                var remote = picture
                var image: SyncedImage? = null
                // (a new item of a known decor – its MDF appeared – takes the texture of the others: applySynced)
                if (picture != null && stored.none { it != null && it.first == picture && it.second != null }) {
                    try {
                        image = texture(picture)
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
                keepKnown(code, seen, seenBands)
                run.error("$code: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                done++
            }
        }
        run.ok = goodEnough(run.failed, decors.size)
        if (run.ok) {
            run.discontinued = store.markDiscontinued(SYNC_PREFIX, seen)
            run.bandsDiscontinued = store.markBandsDiscontinued(SYNC_PREFIX, seenBands)
        } else {
            run.message = "Nie udało się odczytać ${run.failed} z ${decors.size} dekorów – nic nie oznaczono jako wycofane."
        }
    }

    /** The boards (a product of [KronospanPages.BOARD_PRODUCTS] × texture) and edge bands (per texture) of a decor. */
    internal fun items(decor: KronospanDecor): List<SyncedDecor> {
        val code = decor.code.uppercase()
        val boards = mutableListOf<SyncedDecor>()
        for (product in decor.products) {
            val type = KronospanPages.BOARD_PRODUCTS[product.id] ?: continue
            val kind = KIND[product.id]!!
            for (texture in product.textures.ifEmpty { listOf("") }) {
                val seriesCode = seriesCode(code, texture)
                boards += SyncedDecor(
                    syncKey = "$SYNC_PREFIX$kind:${key(code, texture)}",
                    brand = BRAND,
                    type = type,
                    seriesCode = seriesCode,
                    name = decor.name,
                    grainMatters = decor.grainMatters,
                    remoteImage = decor.image,
                    source = SOURCE,
                    thicknesses = product.thicknesses.ifEmpty { null },
                    board = true,
                    band = false,
                    id = store.slug(listOfNotNull(BRAND, ID_PREFIX[product.id], seriesCode).joinToString("-")),
                )
            }
        }
        val bands = mutableListOf<SyncedDecor>()
        val edging = decor.products.firstOrNull { it.id == KronospanPages.EDGING }
        if (edging != null) {
            val boardTextures = boards.map { it.seriesCode.substringAfter(' ', "") }.toSet()
            // the band in the textures of the boards CabiCAD has (K164: of its 6 – PD and PE); a band-only decor – all
            // (none given – aluminium AL01: one band without a texture)
            val textures = edging.textures.filter { it in boardTextures }.ifEmpty { edging.textures }.ifEmpty { listOf("") }
            for (texture in textures) {
                val seriesCode = seriesCode(code, texture)
                val sameTexture = boards.filter { it.seriesCode == seriesCode }.map { it.syncKey }
                bands += SyncedDecor(
                    syncKey = "${SYNC_PREFIX}band:${key(code, texture)}",
                    brand = BRAND,
                    type = BuiltInBands.DECOR_TYPE,
                    seriesCode = seriesCode,
                    name = decor.name,
                    grainMatters = decor.grainMatters,
                    remoteImage = decor.image,
                    source = SOURCE,
                    board = false,
                    band = true,
                    bandThicknesses = edging.thicknesses.ifEmpty { null },
                    bandWidths = edging.rows.mapNotNull { it.replace(',', '.').toDoubleOrNull() }.distinct().sorted().ifEmpty { null },
                    bandId = store.slug("$BRAND-band-$seriesCode"),
                    matchingBoardKeys = sameTexture.ifEmpty { boards.map { it.syncKey } },
                )
            }
        }
        return boards + bands
    }

    /** "K688 PW"; a decor without a texture code (aluminium) – "AL01". */
    private fun seriesCode(code: String, texture: String) = if (texture.isEmpty()) code else "$code $texture"

    /** "K688_PW" in the sync key; "AL01". */
    private fun key(code: String, texture: String) = if (texture.isEmpty()) code else "${code}_$texture"

    /** A decor that could not be read: what the catalog has of it stays as it is (not marked as withdrawn). */
    private fun keepKnown(code: String, seen: MutableSet<String>, seenBands: MutableSet<String>) {
        val known = store.syncedKeys(SYNC_PREFIX).filter { it.substringAfterLast(':').substringBefore('_').equals(code, true) }
        seen += known
        seenBands += known
    }

    /** The texture: the decor's image turned upright when wide, [textureWidthMm] wide (its height by the proportions). */
    private fun texture(url: String): SyncedImage {
        pause(requestDelayMs)
        val bytes = http.get(url) ?: throw CatalogHttpException("nie ma obrazu")
        val (w, h) = TextureImages.dimensions(bytes) ?: throw CatalogHttpException("to nie jest obraz")
        val image = TextureImages.prepare(bytes, w > h, StoredBoardCatalogRepository.MAX_SIDE)
        val long = textureWidthMm * max(w, h) / min(w, h)
        return SyncedImage(TextureImages.jpeg(image), TextureSize(round1(textureWidthMm), round1(long)), TextureImages.averageColor(image))
    }

    private fun allowedImage(url: String): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme in setOf("http", "https") && uri.host == baseHost
    }

    private fun round1(value: Double) = (value * 10).roundToInt() / 10.0

    companion object {
        const val SOURCE_ID = "kronospan"
        const val SYNC_PREFIX = "kronospan:"
        const val BRAND = "Kronospan"
        const val SOURCE = "kronospan.com – synchronizacja"
        /** The sync key's part of a product: "kronospan:pb:K688_PW". */
        private val KIND = mapOf(1 to "pb", 2 to "mdf", 13 to "hdf")
        /** The id's part of a product: "kronospan-k688-pw" (chipboard), "kronospan-mdf-k688-pw". */
        private val ID_PREFIX = mapOf(1 to null, 2 to "mdf", 13 to "hdf")
        /** Decor pages read at most to find the chipboard / MDF pages. */
        private const val MAX_DISCOVERY = 5
    }
}
