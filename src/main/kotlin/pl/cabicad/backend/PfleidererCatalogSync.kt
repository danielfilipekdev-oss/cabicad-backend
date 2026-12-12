package pl.cabicad.backend

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.jsoup.Jsoup
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.net.URI
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---- pfleiderer.com pages -----------------------------------------------------------------------------------------

/** A decor of a product's list ("R20006", "Dąb Sonoma"). */
data class PfleidererListed(val code: String, val name: String)

/** A product page's configurator (`window.EPF_CONFIG`): its decors, thicknesses and structures. */
data class PfleidererProduct(val name: String, val decors: List<PfleidererListed>, val thicknesses: List<Double>, val structures: Set<String>)

/** A structure of a decor ("RU", "Rustic Wood"). */
data class PfleidererStructure(val code: String, val name: String)

/** What a decor page says: its name, the structures it is made in as a melamine faced board, its image and real size. */
data class PfleidererDecor(
    val code: String,
    /** "Dąb Sonoma" */
    val name: String,
    /** The structures with a mark in the column "Płyta melaminowana (MFB)" of the availability table. */
    val mfbStructures: List<PfleidererStructure>,
    /** The decor's piece ("Fragment dekoru 1.270 x 1.270 mm" – the page's large image of it); null – none. */
    val image: String?,
    /** Its real size [mm] (width × height of the image). */
    val imageMm: Pair<Double, Double>?,
)

/**
 * Reads the public, server-rendered pages of pfleiderer.com (pl-pl): a product's page – its configurator
 * (`window.EPF_CONFIG` in the HTML: the decors, thicknesses and structures it is offered in) – and a decor's page
 * (h1 "Dąb Sonoma R20006", the availability table – structures × product groups, the header slider's image of the
 * decor piece with its size). The configurator's search API is not used.
 */
object PfleidererPages {
    private val CODE = Regex("^[A-Z]{1,2}\\d{4,6}$")
    private val STRUCTURE = Regex("^[A-Z]{1,5}$")
    /** "…-decor-detail-1-270-x-1-270-mm-…" / "…-detail-100-x-100-mm-…" → the size (dashes – thousands). */
    private val FILE_SIZE = Regex("detail-(\\d{1,2}(?:-\\d{3})?|\\d{1,4})-x-(\\d{1,2}(?:-\\d{3})?|\\d{1,4})-mm")
    private val TEXT_SIZE = Regex("(\\d{1,2}[.\\s]?\\d{3}|\\d{2,4})\\s*[x×]\\s*(\\d{1,2}[.\\s]?\\d{3}|\\d{2,4})\\s*mm")

    /** The product page's configurator (null – no configurator on the page). */
    fun product(html: String, mapper: ObjectMapper): PfleidererProduct? {
        val config = json(html, "window.EPF_CONFIG", mapper) ?: return null
        val filters = config.path("morefilters").toList() + config.path("filters").toList()
        fun filter(name: String) = filters.firstOrNull { it.path("name").asText() == name }?.path("options")
        val decors = filter("decor")?.mapNotNull { o ->
            val code = o.path("data").path("title").asText().trim().uppercase()
            if (!CODE.matches(code)) null else PfleidererListed(code, o.path("data").path("subtitle").asText().trim().ifEmpty { code })
        }.orEmpty().distinctBy { it.code }
        val thicknesses = filter("dicke")?.mapNotNull { number(it.asText()) }?.filter { it in 2.0..100.0 }?.distinct()?.sorted().orEmpty()
        val structures = filter("struktur")?.mapNotNull { o -> (if (o.isObject) o.path("value").asText() else o.asText()).trim().uppercase().takeIf { STRUCTURE.matches(it) } }?.toSet().orEmpty()
        val name = Jsoup.parse(html).selectFirst("h1")?.text()?.trim().orEmpty()
        return PfleidererProduct(name, decors, thicknesses, structures)
    }

    /** The decor page (null – not a decor page). */
    fun decor(html: String, code: String, pageUrl: String): PfleidererDecor? {
        val doc = Jsoup.parse(html, pageUrl)
        val title = doc.selectFirst("h1")?.text()?.replace(' ', ' ')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val name = title.replace(Regex("\\s*\\b${Regex.escape(code)}\\b\\s*", RegexOption.IGNORE_CASE), " ").trim().ifEmpty { code }
        // the availability table: the column of melamine faced boards
        val structures = mutableListOf<PfleidererStructure>()
        for (table in doc.select("table")) {
            val head = table.select("thead th").map { it.text() }
            val column = head.indexOfFirst { it.contains("MFB") || it.contains("melamin", true) }
            if (column <= 0) continue
            for (row in table.select("tbody tr")) {
                val th = row.selectFirst("th") ?: continue
                val sc = th.selectFirst("b")?.text()?.trim()?.uppercase() ?: th.text().trim().substringBefore(' ').uppercase()
                if (!STRUCTURE.matches(sc)) continue
                val cell = row.select("td").getOrNull(column - 1) ?: continue
                if (cell.selectFirst("[aria-label=yes]") == null && !cell.text().contains('⏺')) continue
                structures += PfleidererStructure(sc, th.text().trim().removePrefix(sc).trim().ifEmpty { sc })
            }
            break
        }
        // the decor piece: the header slider's item with its download ("…-decor-detail-1-270-x-1-270-mm-…")
        var image: String? = null
        var mm: Pair<Double, Double>? = null
        for (item in doc.select(".global-simple-slider__slider-item")) {
            val download = item.selectFirst("a.file-download[href*=decor-detail]") ?: continue
            val big = item.selectFirst("a.lightbox[href], a.product-header--lightbox-link[href]")?.absUrl("href")?.takeIf { it.isNotEmpty() }
                ?: item.selectFirst("img[src]")?.absUrl("src")
            image = big
            mm = size(download.attr("href")) ?: size(download.text())
            break
        }
        if (image == null) {
            // no piece – the 100 × 100 mm detail
            val item = doc.select(".global-simple-slider__slider-item a.lightbox[href*=detail-100-x-100-mm], .global-simple-slider__slider-item a.product-header--lightbox-link[href*=detail-100-x-100-mm]").firstOrNull()
            image = item?.absUrl("href")?.takeIf { it.isNotEmpty() }
            mm = image?.let { size(it) }
        }
        return PfleidererDecor(code, name, structures, image, mm)
    }

    /** Woods ("R…" – wood reproductions) have a grain direction; plain colours, materials, stones, metals – not. */
    fun grain(code: String) = code.startsWith("R")

    /** "decor-detail-1-270-x-1-270-mm" / "1.270 x 1.270 mm" → 1270 to 1270. */
    fun size(text: String): Pair<Double, Double>? {
        FILE_SIZE.find(text)?.let { m ->
            val a = m.groupValues[1].replace("-", "").toDoubleOrNull()
            val b = m.groupValues[2].replace("-", "").toDoubleOrNull()
            if (a != null && b != null && a >= 10 && b >= 10) return a to b
        }
        TEXT_SIZE.find(text)?.let { m ->
            val a = m.groupValues[1].replace(Regex("[.\\s]"), "").toDoubleOrNull()
            val b = m.groupValues[2].replace(Regex("[.\\s]"), "").toDoubleOrNull()
            if (a != null && b != null && a >= 10 && b >= 10) return a to b
        }
        return null
    }

    /** The JSON value assigned in a script: `window.EPF_CONFIG = { … };`. */
    private fun json(html: String, name: String, mapper: ObjectMapper): JsonNode? {
        val i = html.indexOf("$name = ").takeIf { it >= 0 } ?: html.indexOf("$name=").takeIf { it >= 0 } ?: return null
        val start = html.indexOf('{', i).takeIf { it >= 0 } ?: return null
        return runCatching { mapper.factory.createParser(html.substring(start)).use { mapper.readTree<JsonNode>(it) } }.getOrNull()
    }

    private fun number(text: String) = text.trim().replace(',', '.').toDoubleOrNull()?.let { (it * 10).roundToInt() / 10.0 }
}

// ---- the sync -----------------------------------------------------------------------------------------------------

/**
 * Keeps the Pfleiderer boards of the catalog up to date with pfleiderer.com (the Polish site): a background job like
 * [EggerCatalogSync], within the site's robots.txt (`request-delay-ms` between its requests). The product page of
 * "DecoBoard P2" (melamine faced chipboard) gives its decors (Polish offer), thicknesses and structures; every decor's
 * page – the structures it is made in as a melamine faced board (those of DecoBoard P2) and the decor piece's image
 * with its real size ("Fragment dekoru 1.270 x 1.270 mm"; the page's large processed image – the original files are
 * closed by robots.txt). A board per decor and structure ("pfleiderer-r20006-ru", chipboard) with the product's
 * thicknesses; grain – woods ("R…"). The edge bands – Ostermann's from ostermann.eu ([OstermannBandSync]), else one in
 * the board's decor "do dobrania". Decors / structures / thicknesses gone are marked, not removed. The state –
 * `<data-dir>/catalog-sync-pfleiderer.json` (+ `catalog-sync-pfleiderer-bands.json`).
 */
@Component
class PfleidererCatalogSync(
    store: StoredBoardCatalogRepository,
    http: CatalogHttp,
    mapper: ObjectMapper,
    @Value("\${cabicad.data-dir:./data}") dataDir: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.enabled:true}") schedulerEnabled: Boolean,
    @Value("\${cabicad.catalog.pfleiderer-sync.base-url:https://www.pfleiderer.com}") baseUrl: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.product-path:/pl-pl/produkty/plyty-powlekane/szczegoly/decoboard-p2}") private val productPath: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.decor-path:/pl-pl/produkty/dekory/szczegoly/}") private val decorPath: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.request-delay-ms:2000}") private val requestDelayMs: Long,
    @Value("\${cabicad.catalog.pfleiderer-sync.bands-base-url:https://www.ostermann.eu}") bandsBaseUrl: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.bands-locale:pl_PL}") bandsLocale: String,
    @Value("\${cabicad.catalog.pfleiderer-sync.bands-delay-ms:8000}") bandsDelayMs: Long,
    @Value("\${cabicad.catalog.pfleiderer-sync.bands-refresh-days:30}") bandsRefreshDays: Long,
) : CatalogSyncJob(store, http, mapper, dataDir, "catalog-sync-pfleiderer.json", schedulerEnabled, baseUrl) {
    override val sourceId = SOURCE_ID
    override val sourceName = BRAND
    override val schedulerEnv = "CABICAD_PFLEIDERER_SYNC"

    private val json = mapper
    private val bandSync = OstermannBandSync(
        store, http, mapper, bandsBaseUrl, bandsLocale, bandsDelayMs, bandsRefreshDays,
        java.nio.file.Path.of(dataDir).toAbsolutePath().normalize().resolve("catalog-sync-pfleiderer-bands.json"),
        BRAND, OSTERMANN_SLUG, SYNC_PREFIX,
    )

    /** The job: every hour (the first check four minutes after the start – after the others) – a sync when one is due. */
    @Scheduled(
        initialDelayString = "\${cabicad.catalog.pfleiderer-sync.initial-delay-ms:240000}",
        fixedDelayString = "\${cabicad.catalog.pfleiderer-sync.check-interval-ms:3600000}",
    )
    fun scheduled() = runIfDue()

    override fun syncSite(run: SyncCounts) {
        val robots = RobotsRules.parse(text("$base/robots.txt"))
        if (!robots.allowed(productPath) || !robots.allowed(decorPath)) throw SyncAbort("robots.txt serwisu nie pozwala na pobieranie dekorów.")
        val delay = pageDelayMs(robots)
        fun page(path: String): String? {
            if (!robots.allowed(path)) return null
            checkInterrupted()
            pause(delay)
            return text(base + path)
        }

        progress = CatalogSyncProgress("products", 0, 0)
        val productHtml = page(productPath) ?: throw SyncAbort("Brak strony płyty ($base$productPath).")
        val product = PfleidererPages.product(productHtml, json)?.takeIf { it.decors.isNotEmpty() }
            ?: throw SyncAbort("Nie znaleziono dekorów na $base$productPath – może zmieniła się budowa serwisu.")
        run.found = product.decors.size
        val known = store.syncedKeys(BOARD_PREFIX)
        val seen = HashSet<String>()
        val boards = mutableListOf<Pair<String, SyncedDecor>>()
        var done = 0
        for (listed in product.decors) {
            checkInterrupted()
            progress = CatalogSyncProgress("decors", done, product.decors.size)
            val code = listed.code
            try {
                val path = decorPath + code.lowercase()
                val decor = page(path)?.let { PfleidererPages.decor(it, code, base + path) }
                if (decor == null) {
                    run.failed++
                    keepKnown(code, seen)
                    run.error("$code: nie da się odczytać strony dekoru")
                    continue
                }
                val items = items(decor, listed, product)
                if (items.isEmpty()) {
                    run.skipped++
                    run.error("$code: brak struktury płyty melaminowanej na stronie dekoru")
                    continue
                }
                items.forEach {
                    seen += it.syncKey
                    boards += it.seriesCode to it
                }
                val picture = decor.image?.takeIf { allowedImage(it, robots) }
                val stored = items.map { store.synced(it.syncKey)?.let { b -> b.remoteImage to b.textureFile } }
                val oldRemote = stored.firstNotNullOfOrNull { it?.first }
                var remote = picture
                var image: SyncedImage? = null
                if (picture != null && stored.none { it != null && it.first == picture && it.second != null }) {
                    try {
                        image = texture(picture, decor.imageMm)
                        run.images++
                    } catch (e: InterruptedException) {
                        throw e
                    } catch (e: Exception) {
                        remote = oldRemote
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
        run.ok = goodEnough(run.failed, product.decors.size)
        if (!run.ok) {
            run.message = "Nie udało się odczytać ${run.failed} z ${product.decors.size} dekorów – nic nie oznaczono jako wycofane."
        } else if (known.size >= MIN_KNOWN && seen.count { it in known } < known.size / 2) {
            run.ok = false
            run.message = "Strona płyty podała tylko ${product.decors.size} dekorów (w katalogu ${known.size} płyt) – nic nie oznaczono jako wycofane."
        } else {
            run.discontinued = store.markDiscontinued(BOARD_PREFIX, seen)
        }
        if (bandSync.enabled) bandSync.sync(run, boards, ::pause, ::checkInterrupted) { progress = it }
    }

    /** The boards of a decor: one per structure it is made in as DecoBoard P2 ("pfleiderer-r20006-ru"). */
    internal fun items(decor: PfleidererDecor, listed: PfleidererListed, product: PfleidererProduct): List<SyncedDecor> {
        val code = decor.code.uppercase()
        // the structures of the decor as a melamine faced board that DecoBoard P2 has (none known – all of them)
        val structures = decor.mfbStructures.filter { product.structures.isEmpty() || it.code in product.structures }
            .ifEmpty { decor.mfbStructures }
        val given = listed.name.takeIf { !it.equals(code, true) } ?: decor.name
        val name = if (given.uppercase() == given) SwissKronoPages.displayName(given) else given
        return structures.distinctBy { it.code }.map { s ->
            val seriesCode = "$code ${s.code}"
            SyncedDecor(
                syncKey = "$BOARD_PREFIX${code}_${s.code}",
                brand = BRAND,
                type = "CHIPBOARD",
                seriesCode = seriesCode,
                name = if (s.name.isEmpty() || s.name.equals(s.code, true)) name else "$name (${s.name})",
                grainMatters = PfleidererPages.grain(code),
                remoteImage = decor.image,
                source = SOURCE,
                thicknesses = product.thicknesses.ifEmpty { null },
                board = true,
                band = false,
                id = store.slug("$BRAND-$seriesCode"),
            )
        }
    }

    /** Between the site's pages: its robots.txt's Crawl-delay, at least `request-delay-ms`. */
    internal fun pageDelayMs(robots: RobotsRules) = max(requestDelayMs, robots.crawlDelayMs)

    /** A decor that could not be read: what the catalog has of it stays (not marked as withdrawn). */
    private fun keepKnown(code: String, seen: MutableSet<String>) {
        seen += store.syncedKeys(BOARD_PREFIX).filter { it.removePrefix(BOARD_PREFIX).substringBefore('_').equals(code, true) }
    }

    /** The texture: the decor piece's image upright, with its real size (none given – 1300 mm the longer side). */
    private fun texture(url: String, mm: Pair<Double, Double>?): SyncedImage {
        pause(requestDelayMs)
        val bytes = http.get(url) ?: throw CatalogHttpException("nie ma obrazu")
        val (w, h) = TextureImages.dimensions(bytes) ?: throw CatalogHttpException("to nie jest obraz")
        val image = TextureImages.prepare(bytes, w > h, StoredBoardCatalogRepository.MAX_SIDE)
        val (a, b) = mm ?: (1300.0 to 1300.0 * min(w, h) / max(w, h))
        val size = if (w == h) TextureSize(round1(a), round1(b)) else TextureSize(round1(min(a, b)), round1(max(a, b)))
        return SyncedImage(TextureImages.jpeg(image), size, TextureImages.averageColor(image))
    }

    private fun allowedImage(url: String, robots: RobotsRules): Boolean {
        val uri = runCatching { URI.create(url) }.getOrNull() ?: return false
        return uri.scheme in setOf("http", "https") && uri.host == baseHost && robots.allowed(uri.rawPath ?: return false)
    }

    private fun round1(value: Double) = (value * 10).roundToInt() / 10.0

    companion object {
        const val SOURCE_ID = "pfleiderer"
        const val SYNC_PREFIX = "pfleiderer:"
        const val BOARD_PREFIX = "${SYNC_PREFIX}pb:"
        const val BRAND = "Pfleiderer"
        const val SOURCE = "pfleiderer.com – synchronizacja"
        /** Ostermann's addresses of Pfleiderer boards: "/pl_PL/product/pfleiderer-r20041-ru-r-4289-ru-dark-castle-oak". */
        private const val OSTERMANN_SLUG = "pfleiderer"
        private const val MIN_KNOWN = 20
    }
}
