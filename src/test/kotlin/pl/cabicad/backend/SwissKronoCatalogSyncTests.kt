package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync of the board catalog with swisskrono.com – on pages built like the real ones (pl-pl), without the network. */
class SwissKronoCatalogSyncTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    // ---- pages --------------------------------------------------------------------------------------------------

    @Test
    fun `list of decors - the links to the model's page as given (cHash), each once, no filters`() {
        val links = SwissKronoPages.productLinks(Site.listingPage(listOf(D2840, U190_SE, U190_PE)), "$BASE$COLLECTION")
        assertEquals(
            listOf("$PRODUCT?product=000000000010108019&cHash=c0", "$PRODUCT?product=000000000010108101&cHash=c1", "$PRODUCT?product=000000000010108102&cHash=c2"),
            links,
        )
    }

    @Test
    fun `model page - every decor and structure, the rapports' sizes, the thicknesses of the formats' rows`() {
        val model = SwissKronoPages.model(Site.productPage(Site().products, Site.TABLE), mapper)
        assertNotNull(model)
        assertEquals("melamine_faced_particleboard_p2", model.key)
        assertEquals("Płyta wiórowa laminowana P2", model.name)
        assertEquals(listOf("D2840 OW", "U190 SE", "U190 PE", "D20240 CX", "D3274 BS", "K101 SE", "D375 SE"), model.products.map { "${it.decor} ${it.structure}" })
        assertEquals(listOf(10.0, 12.0, 15.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 38.0), model.thicknesses)
        val d2840 = model.products.first()
        assertEquals("DĄB KRÓLEWSKI", d2840.decorLabel)
        assertEquals("ONE Wood", d2840.structureLabel)
        assertEquals(1300.0 to 600.0, d2840.rapportMm)
        assertEquals("$IMG/webp_format_1200x1200/740688-mfc-d2840-royal-oak-orig.webp", d2840.rapportImage)
        assertEquals(500.0 to 500.0, d2840.fragmentMm)
        assertNull(model.products.first { it.decor == "K101" }.rapportImage)
        assertEquals("Mat", model.products.first { it.decor == "U190" && it.structure == "PE" }.structureLabel.trim())
        assertNull(SwissKronoPages.model("<html><body><p>404</p></body></html>", mapper))
    }

    @Test
    fun `sizes, grain and names`() {
        assertEquals(1300.0 to 675.0, SwissKronoPages.dimensions("1300 xx 675 mm"))
        assertEquals(1740.0 to 1410.0, SwissKronoPages.dimensions("1740 x 1410mm"))
        assertEquals(1300.0 to 780.0, SwissKronoPages.dimensions("1300 x 780 mm "))
        assertNull(SwissKronoPages.dimensions(null))
        assertNull(SwissKronoPages.dimensions("fragment dekoru"))

        assertTrue(SwissKronoPages.grain("D2840", "DĄB KRÓLEWSKI"))
        assertTrue(SwissKronoPages.grain("D20200", "LAMELE KREMOWE"))
        assertFalse(SwissKronoPages.grain("D3274", "BETON"))
        assertFalse(SwissKronoPages.grain("D4878", "WYTRAWNY SZARY KAMIEŃ"))
        assertFalse(SwissKronoPages.grain("D30100", "LEN KREMOWY"))
        assertFalse(SwissKronoPages.grain("D4452", "TYTAN SREBRNY"))
        assertFalse(SwissKronoPages.grain("U190", "CZARNY"))
        assertFalse(SwissKronoPages.grain("K101", "BIAŁY"))

        assertEquals("Dąb Helsinki (Carmen)", SwissKronoPages.displayName("DĄB HELSINKI (CARMEN)"))
        assertEquals("Biały Korpus", SwissKronoPages.displayName(" BIAŁY KORPUS"))

        // the rapport upright: 554 × 1200 px, "1300 x 600 mm" – along the board (its height) × across
        assertEquals(SwissKronoTexture(false, 600.0, 1300.0), SwissKronoPages.texture(554, 1200, 1300.0 to 600.0, 1300.0))
        // SenseSation: 1200 × 820 px, "1400 x 2070 mm" – the whole width of the board across
        assertEquals(SwissKronoTexture(false, 2070.0, 1400.0), SwissKronoPages.texture(1200, 820, 1400.0 to 2070.0, 1300.0))
        // lying: turned
        assertEquals(SwissKronoTexture(true, 600.0, 1300.0), SwissKronoPages.texture(1200, 554, 1300.0 to 600.0, 1300.0))
        // no size: the longer side 1300 mm
        assertEquals(SwissKronoTexture(false, 650.0, 1300.0), SwissKronoPages.texture(20, 40, null, 1300.0))
        // a size that does not fit: its length, the width by the proportions
        assertEquals(SwissKronoTexture(false, 1300.0, 1300.0), SwissKronoPages.texture(1000, 1000, 1300.0 to 600.0, 1300.0))
    }

    @Test
    fun `the site's Crawl-delay between its pages`() {
        val (_, sync) = setup(Site())
        assertEquals(10_000, sync.pageDelayMs(RobotsRules.parse(Site.REAL_ROBOTS)))
        assertEquals(0, sync.pageDelayMs(RobotsRules.parse(null)))
        assertTrue(RobotsRules.parse(Site.REAL_ROBOTS).allowed("$PRODUCT?product=000000000010108019&cHash=c0"))
        assertFalse(RobotsRules.parse(Site.REAL_ROBOTS).allowed("$COLLECTION?filter[colors][0]=beige&cHash=x"))
    }

    // ---- the sync -----------------------------------------------------------------------------------------------

    @Test
    fun `first sync - a board per decor and structure with the thicknesses, the rapport's real size, one texture per decor`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertEquals(6, run.found) // decors: D2840, U190 (2 structures), D20240, D3274, K101, D375
        assertEquals(7, run.added)
        assertEquals(0, run.bandsAdded)
        assertEquals(6, run.images)

        val boards = store.catalog().boards.filter { it.brand == "Swiss Krono" }.associateBy { it.id }
        assertEquals(
            setOf("swiss-krono-d2840-ow", "swiss-krono-u190-se", "swiss-krono-u190-pe", "swiss-krono-d20240-cx", "swiss-krono-d3274-bs", "swiss-krono-k101-se", "swiss-krono-d375-se"),
            boards.keys,
        )
        val oak = boards.getValue("swiss-krono-d2840-ow")
        assertEquals("CHIPBOARD", oak.type)
        assertEquals("D2840 OW", oak.seriesCode)
        assertEquals("Dąb Królewski (ONE Wood)", oak.name)
        assertTrue(oak.grainMatters)
        assertEquals(listOf(10.0, 12.0, 15.0, 16.0, 18.0, 19.0, 22.0, 25.0, 28.0, 38.0), oak.thicknesses)
        assertEquals("swisskrono", oak.managed)
        assertEquals(TextureSize(600.0, 1300.0), oak.textureSize)
        assertEquals(TextureSize(2070.0, 1400.0), boards.getValue("swiss-krono-d20240-cx").textureSize)
        assertEquals(TextureSize(500.0, 500.0), boards.getValue("swiss-krono-k101-se").textureSize) // no rapport: the fragment
        assertEquals(TextureSize(600.0, 1300.0), boards.getValue("swiss-krono-d375-se").textureSize) // lying – turned
        // U190: the WebP rapport without a size (20 × 40 px – 1300 mm long), shared by both structures
        val black = boards.getValue("swiss-krono-u190-se")
        assertEquals(TextureSize(650.0, 1300.0), black.textureSize)
        assertEquals(black.textureUrl, boards.getValue("swiss-krono-u190-pe").textureUrl)
        assertEquals("Czarny (Mat)", boards.getValue("swiss-krono-u190-pe").name)
        assertFalse(black.grainMatters)
        assertFalse(boards.getValue("swiss-krono-d3274-bs").grainMatters)
        val textures = Files.list(dataDir(store).resolve("board-textures")).use { it.toList() }
        assertEquals(6, textures.size)

        // robots.txt first, the list and one product page – the images from the image server, one per decor
        assertEquals("$BASE/robots.txt", site.requests.first())
        assertEquals(1, site.requests.count { it == "$BASE$COLLECTION" })
        assertEquals(1, site.requests.count { it.startsWith("$BASE$PRODUCT") })
        assertEquals(6, site.requests.count { it.startsWith(IMG) })

        // the next sync: nothing changes, no image again
        site.requests.clear()
        sync.sync("schedule")
        val again = sync.status().lastRun!!
        assertTrue(again.ok, again.message)
        assertEquals(0, again.added + again.updated)
        assertEquals(7, again.unchanged)
        assertEquals(0, again.images)
        assertTrue(site.requests.none { it.startsWith(IMG) })
    }

    @Test
    fun `changes - a thickness withdrawn, a structure gone, a new structure takes the decor's texture, a decor gone`() {
        val site = Site()
        val (store, sync) = setup(site)
        sync.sync("manual")
        site.table = Site.TABLE.replace("/38 mm", " mm")
        site.products.remove(U190_PE)
        site.products.remove(D3274)
        site.products += D2840.copy(structure = "SM", structureLabel = "Gładka", key = "000000000010109999")
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        val boards = store.catalog().boards.associateBy { it.id }
        val oak = boards.getValue("swiss-krono-d2840-ow")
        assertEquals(listOf(38.0), oak.discontinuedThicknesses)
        assertFalse(38.0 in oak.thicknesses)
        assertTrue(boards.getValue("swiss-krono-u190-pe").discontinued)
        assertTrue(boards.getValue("swiss-krono-d3274-bs").discontinued)
        assertFalse(boards.getValue("swiss-krono-u190-se").discontinued)
        assertEquals(2, run.discontinued)
        val smooth = boards.getValue("swiss-krono-d2840-sm")
        assertEquals(oak.textureUrl, smooth.textureUrl) // no download for it
        assertEquals(oak.textureSize, smooth.textureSize)
        assertEquals("Dąb Królewski (Gładka)", smooth.name)
        assertEquals(0, run.images)
        assertEquals(1, run.added)
    }

    @Test
    fun `failures - robots, no list, no links, a broken product page, an image, a page cut short`() {
        val site = Site()
        val (store, sync) = setup(site)

        // the first product page does not answer – the next link
        site.brokenProducts += "000000000010108019"
        sync.sync("manual")
        var run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertEquals(7, run.added)
        assertTrue(run.errors.single().startsWith("strona produktu"), run.errors.toString())
        site.brokenProducts.clear()

        // an image that cannot be read: the board without a texture, the next sync tries again
        val fresh = Site()
        val (store2, sync2) = setup(fresh)
        fresh.brokenImages += "896641-K101_Main.webp"
        sync2.sync("manual")
        run = sync2.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertTrue(run.errors.single().startsWith("K101: obraz"), run.errors.toString())
        assertNull(store2.catalog().boards.first { it.id == "swiss-krono-k101-se" }.textureUrl)
        fresh.brokenImages.clear()
        sync2.sync("manual")
        assertEquals(1, sync2.status().lastRun!!.images)
        assertNotNull(store2.catalog().boards.first { it.id == "swiss-krono-k101-se" }.textureUrl)

        // an image from another host – not downloaded
        val other = Site()
        other.products[0] = D2840.copy(rapport = "https://evil.test/x.webp")
        val (store3, sync3) = setup(other)
        sync3.sync("manual")
        assertTrue(other.requests.none { "evil" in it })
        assertNull(store3.catalog().boards.first { it.id == "swiss-krono-d2840-ow" }.textureUrl)

        // a page cut short: half of many boards gone at once – nothing marked
        val many = Site()
        many.products += (1..20).map { Item("U${1000 + it}", "SZARY $it", "SM", "Gładka", key = "0000000000102${it.toString().padStart(5, '0')}") }
        val (store4, sync4) = setup(many)
        sync4.sync("manual")
        assertEquals(27, store4.catalog().boards.count { it.brand == "Swiss Krono" })
        many.products.removeAll { it.decor.startsWith("U1") }
        sync4.sync("manual")
        run = sync4.status().lastRun!!
        assertFalse(run.ok)
        assertTrue(run.message!!.contains("tylko"), run.message)
        assertEquals(0, store4.catalog().boards.count { it.discontinued })

        site.robots = "User-agent: *\nDisallow: /pl-pl/produkty/\n"
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("robots.txt"))
        site.robots = "User-agent: *\nDisallow: *?filter*\n"
        site.noListing = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("Brak listy dekorów"))
        site.noListing = false
        site.listingWithoutLinks = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("Nie znaleziono dekorów"))
        site.listingWithoutLinks = false
        site.productWithoutModel = true
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("Nie udało się odczytać dekorów"))
        assertEquals(0, store.catalog().boards.count { it.discontinued })
        assertEquals("swisskrono", sync.status().source)
        assertEquals("CABICAD_SWISSKRONO_SYNC", sync.status().schedulerEnv)
    }

    // ---- the edge bands (ostermann.eu) ---------------------------------------------------------------------------

    @Test
    fun `ostermann pages - board pages in the sitemap, the bands of a board with their match, a band's sizes`() {
        val pages = OstermannPages.boardPages(OstermannPages.locations(Ostermann().commerce()), "swiss-krono", "pl_PL")
        assertEquals(listOf("D2840 PR", "U190 SE", "U190 PE", "D20240 CX", "D3274 BS", "K101 SE", "D344"), pages.keys.toList())
        assertEquals(listOf("/pl_PL/product/swiss-krono-d2840-pr-royal-oak"), pages["D2840 PR"])
        val matches = OstermannPages.matches(Ostermann.boardPage(Ostermann.BOARDS.getValue("D2840 PR")), "$OST/pl_PL/product/x")
        assertEquals(listOf("046.1374", "T46.1374", "055.9999"), matches.map { it.article })
        assertEquals("Obrzeże ABS Oak White pory drewna", matches[0].name)
        assertEquals(listOf("passend", "passend", "leichte_abweichung"), matches.map { it.match })
        assertEquals(listOf("046.1374", "T46.1374"), OstermannPages.best(matches).map { it.article }) // the matching ones
        // only close ones – those; a necessary accessory (glue) – not a band
        val beton = OstermannPages.matches(Ostermann.boardPage(Ostermann.BOARDS.getValue("D3274 BS")), "$OST/pl_PL/product/x")
        assertEquals(listOf("04E.9296"), OstermannPages.best(beton).map { it.article })
        assertEquals("abweichende_pragung", beton.single().match)
        assertEquals(emptyList(), OstermannPages.matches(Ostermann.boardPage(emptyList()), "$OST/pl_PL/product/x"))
        val band = OstermannPages.band(Ostermann.bandPage(Ostermann.BANDS.getValue("046.1374")))
        assertNotNull(band)
        assertEquals("046.1374", band.article)
        assertEquals("Obrzeże ABS Oak White pory drewna", band.name)
        assertEquals("Obrzeża ABS", band.group)
        assertEquals(listOf(23.0, 33.0, 43.0, 100.0), band.widths)
        assertEquals(listOf(1.0, 2.0), band.thicknesses)
        assertEquals(listOf(0.4), OstermannPages.band(Ostermann.bandPage(Ostermann.BANDS.getValue("T46.1374")))!!.thicknesses)
        // robots.txt with "*" twice – both groups count
        val robots = RobotsRules.parse(Ostermann.ROBOTS)
        assertTrue(robots.allowed("/pl_PL/product/x"))
        assertFalse(robots.allowed("/cart/"))
    }

    @Test
    fun `bands - every board gets a band - Ostermann's matching ones, shared, with sizes and the board's texture, else one in the decor`() {
        val site = Site()
        val (store, sync) = setup(site, bands = true)
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        assertEquals(7, run.added)
        assertEquals(8, run.bandsAdded) // 6 of Ostermann + 2 in the decor (K101 SE – a page without bands, D375 SE – no page)
        val boards = store.catalog().boards.filter { it.brand == "Swiss Krono" }
        val bands = store.bandCatalog().bands.filter { it.managed in MANAGED }.associateBy { it.id }
        assertEquals(
            setOf("ostermann-046-1374", "ostermann-t46-1374", "ostermann-042-2990", "ostermann-052-2990", "ostermann-048-3745", "ostermann-04e-9296", "swiss-krono-band-k101-se", "swiss-krono-band-d375-se"),
            bands.keys,
        )
        // every board has a matching band
        for (b in boards) assertTrue(bands.values.any { b.id in it.matchingBoardIds }, "no band for ${b.id}")
        val oak = boards.first { it.id == "swiss-krono-d2840-ow" }
        val abs = bands.getValue("ostermann-046-1374")
        assertEquals("Ostermann", abs.brand)
        assertEquals(BuiltInBands.DECOR_TYPE, abs.type)
        assertEquals("046.1374", abs.seriesCode)
        assertEquals("Obrzeże ABS Oak White pory drewna", abs.name)
        assertEquals(listOf(1.0, 2.0), abs.thicknesses)
        assertEquals(listOf(23.0, 33.0, 43.0, 100.0), abs.widths)
        assertEquals(listOf("swiss-krono-d2840-ow"), abs.matchingBoardIds) // the decor's page in another structure (PR)
        assertEquals(oak.textureUrl, abs.textureUrl)
        assertTrue(abs.grainMatters)
        assertEquals(listOf(0.4), bands.getValue("ostermann-t46-1374").thicknesses)
        // one band for two boards; a band page that is not there – the band without sizes
        assertEquals(listOf("swiss-krono-u190-pe", "swiss-krono-u190-se"), bands.getValue("ostermann-042-2990").matchingBoardIds)
        assertEquals(emptyList(), bands.getValue("ostermann-052-2990").thicknesses)
        assertTrue(run.errors.any { "052-2990" in it }, run.errors.toString())
        assertEquals(listOf("swiss-krono-d20240-cx"), bands.getValue("ostermann-048-3745").matchingBoardIds) // only close ones
        // nothing at Ostermann: a band in the board's decor, any thickness
        val white = bands.getValue("swiss-krono-band-k101-se")
        assertEquals("Swiss Krono", white.brand)
        assertEquals("K101 SE", white.seriesCode)
        assertEquals("Biały (Drewno Jesionu) – obrzeże w dekorze płyty (do dobrania)", white.name)
        assertEquals(emptyList(), white.thicknesses)
        assertEquals(listOf("swiss-krono-k101-se"), white.matchingBoardIds)
        assertEquals(boards.first { it.id == "swiss-krono-k101-se" }.textureUrl, white.textureUrl)
        assertFalse(white.grainMatters)
        // gently: robots.txt first, the sitemap, the board pages once each, no other producers, no texture downloads for bands
        val ost = site.requests.filter { it.startsWith(OST) }.map { it.removePrefix(OST) }
        assertEquals("/robots.txt", ost.first())
        assertEquals(ost.distinct(), ost)
        assertTrue(ost.none { "egger" in it || "/content/" in it })

        // the next sync – the boards' pages are not read again (30 days), the bands stay
        site.requests.clear()
        sync.sync("schedule")
        val again = sync.status().lastRun!!
        assertTrue(again.ok, again.message)
        assertTrue(site.requests.none { it.startsWith(OST) }, site.requests.toString())
        assertEquals(0, again.bandsDiscontinued)
        assertEquals(8, store.bandCatalog().bands.count { it.managed in MANAGED && !it.discontinued })
    }

    @Test
    fun `bands - changes - a band gone from a board, a new one, a page gone, a new texture of the board`() {
        val site = Site()
        val (store, sync) = setup(site, bands = true, refreshDays = 0)
        sync.sync("manual")
        site.ostermann.boards["U190 PE"] = listOf(Ostermann.Ref("045.0001", "Obrzeże ABS Czarny gładki", "Pasujące"))
        site.ostermann.boards["D20240 CX"] = listOf(Ostermann.Ref("048.3745", "Obrzeże ABS Chêne Giverny miniperl", "Pasujące"))
        site.ostermann.boards.remove("D3274 BS")
        site.products[0] = D2840.copy(rapport = "$IMG/webp_format_1200x1200/999999-d2840-new.webp")
        site.requests.clear()
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertTrue(run.ok, run.message)
        val bands = store.bandCatalog().bands.filter { it.managed in MANAGED }.associateBy { it.id }
        assertEquals(listOf("swiss-krono-u190-se"), bands.getValue("ostermann-042-2990").matchingBoardIds)
        assertEquals(listOf("swiss-krono-u190-pe"), bands.getValue("ostermann-045-0001").matchingBoardIds)
        assertTrue(bands.getValue("ostermann-04e-9296").discontinued) // D3274 BS: no page any more
        assertEquals(listOf("swiss-krono-d3274-bs"), bands.getValue("swiss-krono-band-d3274-bs").matchingBoardIds)
        assertEquals(1, run.bandsDiscontinued)
        // the band pages known with their sizes – not read again; the new one – read
        assertTrue(site.requests.none { "046-1374" in it })
        assertTrue(site.requests.any { "045-0001" in it })
        // the board's new image – its band shows it too
        val oak = store.catalog().boards.first { it.id == "swiss-krono-d2840-ow" }
        assertEquals(oak.textureUrl, bands.getValue("ostermann-046-1374").textureUrl)
    }

    @Test
    fun `bands - ostermann stops answering - what was read is kept, the rest next time, nothing withdrawn`() {
        val site = Site()
        val (store, sync) = setup(site, bands = true, refreshDays = 0)
        sync.sync("manual")
        site.ostermann.blockAfter = 3 // robots, the sitemap index, the list – then nothing
        site.ostermann.boards["U190 SE"] = listOf(Ostermann.Ref("045.0002", "Obrzeże ABS Czarny mat", "Pasujące"))
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertFalse(run.ok)
        assertTrue(run.message!!.contains("przestał odpowiadać"), run.message)
        assertEquals(0, run.bandsDiscontinued)
        val bands = store.bandCatalog().bands.filter { it.managed in MANAGED }
        assertEquals(8, bands.count { !it.discontinued }) // all kept with their boards
        assertTrue(bands.first { it.id == "ostermann-042-2990" }.matchingBoardIds.containsAll(listOf("swiss-krono-u190-pe", "swiss-krono-u190-se")))

        // ostermann.eu not reachable at all / robots.txt – the boards are saved, the bands not
        val (store2, sync2) = setup(Site().also { it.ostermann.robots = "User-agent: *\nDisallow: /pl_PL/\n" }, bands = true)
        sync2.sync("manual")
        assertFalse(sync2.status().lastRun!!.ok)
        assertTrue(sync2.status().lastRun!!.message!!.startsWith("Płyty zapisane, obrzeża nie: robots.txt"), sync2.status().lastRun!!.message)
        assertEquals(7, store2.catalog().boards.count { it.brand == "Swiss Krono" })
        assertEquals(0, store2.bandCatalog().bands.count { it.managed in MANAGED })
    }

    @Test
    fun `WebP images are read`() {
        assertEquals(20 to 40, TextureImages.dimensions(WEBP))
        val image = TextureImages.prepare(WEBP, false, 2048)
        assertEquals(20, image.width)
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private val dirs = mutableMapOf<StoredBoardCatalogRepository, java.nio.file.Path>()

    /** [bands] – with the bands from the fake ostermann.eu ([Site.ostermann]); [refreshDays] – how often a board's page is read again. */
    private fun setup(site: Site, bands: Boolean = false, refreshDays: Long = 30): Pair<StoredBoardCatalogRepository, SwissKronoCatalogSync> {
        val dir = Files.createTempDirectory("cabicad-swisskrono-sync")
        val store = StoredBoardCatalogRepository(mapper, dir.toString())
        dirs[store] = dir
        return store to SwissKronoCatalogSync(
            store, site, mapper, dir.toString(), false, BASE, COLLECTION, "img.swisskrono.test", 0, 1300.0,
            if (bands) OST else "", "pl_PL", 0, refreshDays,
        )
    }

    private fun dataDir(store: StoredBoardCatalogRepository) = dirs.getValue(store)

    /** A decor in a structure on the model's page. */
    data class Item(
        val decor: String,
        val label: String,
        val structure: String,
        val structureLabel: String,
        val key: String,
        /** null – no rapport ("" – the default image of the decor's rapport). */
        val rapport: String? = "",
        val dims: String? = null,
        /** The rapport image's pixels (PNG); null – the WebP one (20 × 40). */
        val px: Pair<Int, Int>? = 554 to 1200,
    )

    /** swisskrono.com as a map of URLs: robots.txt, the collection's list, the model's page, the image server. */
    class Site : CatalogHttp {
        val requests = mutableListOf<String>()
        var robots: String? = "User-agent: *\nDisallow: *?filter*\nDisallow: /*filter[\nDisallow: *?data*\n"
        var table = TABLE
        var noListing = false
        var listingWithoutLinks = false
        var productWithoutModel = false
        val brokenProducts = mutableSetOf<String>()
        val brokenImages = mutableSetOf<String>()
        val products = mutableListOf(D2840, U190_SE, U190_PE, D20240, D3274, K101, D375)

        /** ostermann.eu – the bands. */
        val ostermann = Ostermann()

        override fun get(url: String): ByteArray? {
            requests += url
            if (url.startsWith(OST)) return ostermann.get(url.removePrefix(OST))
            if (url.startsWith(IMG)) {
                val name = url.substringAfterLast('/')
                if (name in brokenImages) throw CatalogHttpException("HTTP 500")
                val item = products.firstOrNull { rapportOf(it) == url } ?: products.firstOrNull { fragmentOf(it) == url }
                    ?: return null
                if (fragmentOf(item) == url) return EggerCatalogSyncTests.png(1200, 1200)
                val px = item.px ?: return WEBP
                return EggerCatalogSyncTests.png(px.first, px.second)
            }
            val path = url.removePrefix(BASE)
            if (path == "/robots.txt") return robots?.toByteArray()
            val text = when {
                path == COLLECTION -> if (noListing) null else if (listingWithoutLinks) listingPage(emptyList()) else listingPage(products)
                path.startsWith("$PRODUCT?product=") -> {
                    val key = path.substringAfter("product=").substringBefore('&')
                    if (key in brokenProducts) throw CatalogHttpException("HTTP 500")
                    if (productWithoutModel) "<html><body><h1>P2</h1></body></html>" else productPage(products, table)
                }
                else -> null
            }
            return text?.toByteArray()
        }

        companion object {
            const val TABLE = "<table> \t<tbody> \t\t<tr> \t\t\t<td>Format standardowy</td> \t\t\t<td>2800 x 2070 x 18mm</td> \t\t</tr> \t\t" +
                "<tr> \t\t\t<td>Format na zamówienie</td> \t\t\t<td>2800 x 2070 x 10/12/15/16/19/22/25/28/38 mm</td> \t\t</tr> \t\t" +
                "<tr> \t\t\t<td colspan=\"2\"><strong>UWAGA!</strong><br /> &nbsp;Oferta standardowa płyt MDF laminowanych:<br /> - K110 SM jednostronnie laminowana, w gr. 16 i 19 mm</td> \t\t</tr> \t</tbody> </table>"

            val REAL_ROBOTS = """
                User-agent: *
                Crawl-delay: 10
                Disallow: /fileadmin/user_upload/jobs/attachments/*
                Disallow: /*/search/?
                Disallow: *?filter*
                Disallow: /*filter[
                Disallow: /*filter%5B
                Disallow: *tx_sk_search*
                Disallow: *?data*

                # Sitemaps Poland
                Sitemap: https://www.swisskrono.com/pl-pl/sitemap.xml
            """.trimIndent()

            fun rapportOf(i: Item) = when (i.rapport) {
                null -> null
                "" -> "$IMG/webp_format_1200x1200/740688-mfc-${i.decor.lowercase()}-orig.webp".let { if (i.decor == "D2840") "$IMG/webp_format_1200x1200/740688-mfc-d2840-royal-oak-orig.webp" else it }
                else -> i.rapport
            }

            fun fragmentOf(i: Item) = "$IMG/webp_format_1200x1200/896641-${i.decor}_Main.webp"

            private fun attr(text: String) = text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#039;")

            fun listingPage(items: List<Item>) = """<!DOCTYPE html><html><body>
                <a href="$COLLECTION?filter[colors][0]=beige&amp;cHash=231717585a51da297c04a275ac20d9fd#c73049">beżowy</a>
                <div class="results-key-73049">""" + items.distinctBy { it.decor + it.structure }.mapIndexed { n, i ->
                val href = "$PRODUCT?product=${i.key}&amp;cHash=c$n"
                """<div class="product decorlist-item" data-decor-type="decor" data-href="$href" data-caption="${i.decor} ${i.label}">
                    <a href="$href" class="object object-hover-effect c-p" data-decor-type="decor"><div class="object-image ">
                    <img data-photoswipe-item="true" alt="${i.label}" src="$IMG/webp_format_600x600/925606-${i.decor}.webp" width="220" height="220"></div>
                    <div class="product-text"><div><span>${i.decor}</span></div><div> <span> ${i.label} </span> </div></div></a></div>"""
            }.joinToString("") + """</div><vue-ajax-infinite-loading class="" result-selector=".results-key-73049" amount-pages="0" path=""></vue-ajax-infinite-loading></body></html>"""

            fun productPage(items: List<Item>, table: String): String {
                val mapper = ObjectMapper()
                val model = mapOf("identifier" to "melamine_faced_particleboard_p2::pl", "key" to "melamine_faced_particleboard_p2", "modelName" to "Płyta wiórowa laminowana P2")
                val products = items.map { i ->
                    mapOf(
                        "identifier" to "${i.key}::pl",
                        "key" to i.key,
                        "realRapportDimensionsPictures" to i.dims,
                        "rapportImage" to null,
                        "image" to "$IMG/webp_format_1200x1200/930460-${i.decor}_MFC_Projection.webp",
                        "model" to model,
                        "decorTop" to mapOf(
                            "identifier" to "${i.decor}::pl",
                            "key" to i.decor,
                            "label" to i.label,
                            "localName" to i.label,
                            "imagePublicName" to "fragment dekoru ok. 500 x 500 mm",
                            "rapportImage" to rapportOf(i),
                            "image" to fragmentOf(i),
                        ),
                        "structureTop" to mapOf("identifier" to "${i.structure}::pl", "key" to i.structure, "label" to i.structureLabel),
                        "isProduct" to 1,
                        "link" to "/pl-pl/products/interiors/all-product-groups/plyta-wiorowa-laminowana-p2/?product=${i.key}&cHash=x",
                    )
                }
                val productsAttr = "createManyModels('product', ${mapper.writeValueAsString(products)})"
                val modelAttr = "createModel('product-model',${mapper.writeValueAsString(model)})"
                return """<!DOCTYPE html><html><head><title>Kolekcja One World</title></head><body><in-page-navigation></in-page-navigation>
                    <product-model-detail :product-model="${attr(modelAttr)}" :products="${attr(productsAttr)}" :show-roomvo="false"
                    :table="${attr(mapper.writeValueAsString(table))}" :decor-side="null" :bottom-decor="createModel('decor', null)"></product-model-detail>
                    </body></html>"""
            }
        }
    }

    /** ostermann.eu as a map of paths: robots.txt, the sitemap index and lists, board pages, band pages. */
    class Ostermann {
        data class Ref(val article: String, val name: String, val label: String)

        var robots: String? = ROBOTS
        /** After this many more requests every request fails (the site blocks frequent visitors); null – never. */
        var blockAfter: Int? = null
            set(value) {
                field = value
                count = 0
            }
        private var count = 0
        val boards = LinkedHashMap(BOARDS)

        fun get(path: String): ByteArray? {
            count++
            blockAfter?.let { if (count > it) throw CatalogHttpException("Connection reset") }
            if (path == "/robots.txt") return robots?.toByteArray()
            val text = when {
                path == "/pl_PL/sitemap.xml" -> """<?xml version="1.0" encoding="UTF-8"?><sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                    <sitemap><loc>https://www.ostermann.test/pl_PL/commerce/sitemap.xml</loc></sitemap>
                    <sitemap><loc>https://www.ostermann.test/pl_PL/content/sitemap-1.xml</loc></sitemap></sitemapindex>"""
                path == "/pl_PL/commerce/sitemap.xml" -> commerce()
                path.startsWith("/pl_PL/product/") -> {
                    val slug = path.removePrefix("/pl_PL/product/")
                    val board = boards.entries.firstOrNull { slugOf(it.key) == slug }
                    when {
                        board != null -> boardPage(board.value)
                        slug == "swiss-krono-k101-se-bialy" -> boardPage(emptyList())
                        else -> BANDS.values.firstOrNull { bandSlug(it) == slug }?.let { bandPage(it) }
                            ?: boards.values.flatten().firstOrNull { bandSlug(it) == slug && it.article != "052.2990" }?.let { bandPage(it) }
                    }
                }
                else -> null
            }
            return text?.toByteArray()
        }

        fun commerce(): String {
            val locs = listOf("/pl_PL/category/obrzeza", "/pl_PL/product/egger-h1145-st10-bardolino-oak") +
                boards.keys.map { "/pl_PL/product/${slugOf(it)}" } + listOf("/pl_PL/product/swiss-krono-k101-se-bialy", "/pl_PL/product/swiss-krono-d344-marsisier-de-france") +
                BANDS.values.map { "/pl_PL/product/${bandSlug(it)}" }
            return """<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">""" +
                locs.distinct().joinToString("") { "<url><loc>https://www.ostermann.test$it</loc><changefreq>daily</changefreq></url>" } + "</urlset>"
        }

        companion object {
            const val ROBOTS = "User-agent: *\nAllow: /\n\nUser-agent: *\nDisallow: /my_ostermann/\nDisallow: /cart/\nDisallow: /checkout/\n\nSitemap: https://www.ostermann.test/pl_PL/sitemap.xml\n"

            /** The boards Ostermann has a page for and the bands it shows ("D2840 PR" – D2840 in another structure; K101 SE – a page without bands). */
            val BOARDS: Map<String, List<Ref>> = linkedMapOf(
                "D2840 PR" to listOf(
                    Ref("046.1374", "Obrzeże ABS Oak White pory drewna", "Pasujące"),
                    Ref("T46.1374", "Cienkie Obrzeże ABS Oak White pory drewna", "Pasujące"),
                    Ref("055.9999", "Obrzeże melaminowe Dąb jasny gładki", "Lekka odchyłka"),
                ),
                "U190 SE" to listOf(Ref("042.2990", "Obrzeże ABS Czarny Jesion porowaty", "Pasujące"), Ref("052.2990", "Obrzeże melaminowe Czarny Jesion porowaty", "Pasujące")),
                "U190 PE" to listOf(Ref("042.2990", "Obrzeże ABS Czarny Jesion porowaty", "Pasujące")),
                "D20240 CX" to listOf(Ref("048.3745", "Obrzeże ABS Chêne Giverny miniperl", "Lekka odchyłka")),
                "D3274 BS" to listOf(Ref("04E.9296", "Obrzeże ABS Łupek iłowy szary struktura kamienia", "Inna struktura"), Ref("099.0001", "Klej topliwy", "Niezbędne akcesoria")),
            )

            val BANDS: Map<String, Ref> = listOf(
                Ref("046.1374", "Obrzeże ABS Oak White pory drewna", "23 33 43 100|1 2"),
                Ref("T46.1374", "Cienkie Obrzeże ABS Oak White pory drewna", "23 33 43|0,4"),
                Ref("042.2990", "Obrzeże ABS Czarny Jesion porowaty", "23 43|1 2"),
                Ref("048.3745", "Obrzeże ABS Chêne Giverny miniperl", "23|1"),
                Ref("04E.9296", "Obrzeże ABS Łupek iłowy szary struktura kamienia", "23 43|0,8 2"),
                Ref("045.0001", "Obrzeże ABS Czarny gładki", "23|1"),
                Ref("045.0002", "Obrzeże ABS Czarny mat", "23|1"),
            ).associateBy { it.article }

            private val NAMES = mapOf("D2840 PR" to "royal-oak", "U190 SE" to "czarny", "U190 PE" to "czarny", "D20240 CX" to "oasis", "D3274 BS" to "beton")

            fun slugOf(key: String) = "swiss-krono-${key.lowercase().replace(' ', '-')}-${NAMES[key] ?: "x"}"

            fun bandSlug(r: Ref) = (r.article.lowercase().replace('.', '-') + "-" + r.name.lowercase()).replace(Regex("[^a-z0-9-]+"), "-")

            private const val SCRIPT = """<script type="module">import mount from '/dist/ssr-entrypoints/ost-product-details.js';mount("ost-product-details", "x", {"storeCode":"pl_PL"}, {"labels":{"referenceLabels":{"additionalLabels":{"passend":"Pasuj\u0105ce","leichte_abweichung":"Lekka odchy\u0142ka","abweichende_pragung":"Inna struktura","tipp":"Rada","uni":"Uni","alternative_article":"Artyku\u0142 alternatywny","notwendiges_zubehor":"Niezb\u0119dne akcesoria","replacement_article":"Artyku\u0142 zast\u0119pczy"},"newBadgeLabel":"NOWO\u015aCI"}}});</script>"""

            fun boardPage(refs: List<Ref>): String {
                val edges = if (refs.isEmpty()) "" else """<section id="edges" class="container"><hr><h3>Pasujące artykuły</h3><div class="grid">""" +
                    refs.joinToString("") { r ->
                        val href = "/pl_PL/product/${bandSlug(r)}"
                        """<div class="card"><div class="flex"><a href="$href"><div class="relative"><div class="badge">ABS</div><img src="https://web.ostermann.test/mamdata/x.jpg"></div></a>
                        <div class="flex-col"><div><div class="h-1"></div><div class="labels"><div class="label">${r.label}</div></div><a href="$href"><div class="name">${r.article}. ${r.name}</div></a></div>
                        <div><a aria-label="Wybierz artykuł" href="$href" title="Wybierz artykuł" type="button"><span>Wybierz artykuł</span></a></div></div></div></div>"""
                    } + "</div></section>"
                return """<!DOCTYPE html><html><body><main><section id="overview" class="container"><h1 class="pb-2.5">Swiss Krono X</h1>
                    <div class="grid"><div class="font-semibold">Numer płyty</div><div>X</div></div></section>$edges</main>$SCRIPT</body></html>"""
            }

            fun bandPage(r: Ref): String {
                val (widths, thicknesses) = r.label.split('|').map { it.split(' ') }
                fun select(id: String, label: String, values: List<String>) = """<div><div><label for="$id">$label</label><div><select placeholder="$label"><option value="" selected="">Wybierz</option>""" +
                    values.mapIndexed { i, v -> """<option value="7${id.length}$i">$v mm</option>""" }.joinToString("") + "</select></div></div></div>"
                return """<!DOCTYPE html><html><body><main><section id="overview" class="container"><h1 class="pb-2.5">${r.article}. ${r.name}</h1>
                    <div class="grid gap-1.5"><div class="font-semibold uppercase">Grupa produktów</div><div class="text">Obrzeża ABS</div></div>
                    <div class="grid gap-1.5"><div class="font-semibold uppercase">Grupa kolorystyczna</div><div class="text">Dąb</div></div>
                    ${select("breite", "Szerokość", widths)}${select("starke", "Grubość", thicknesses)}</section></main>$SCRIPT</body></html>"""
            }
        }
    }

    companion object {
        /** The bands of the sync: Ostermann's (shared by the manufacturers) and Swiss Krono's in the decor. */
        val MANAGED = setOf("swisskrono", "ostermann")
        const val OST = "https://www.ostermann.test"
        const val BASE = "https://www.swisskrono.test"
        const val IMG = "https://img.swisskrono.test"
        const val COLLECTION = "/pl-pl/produkty/produkty-meblowe/plyty-laminowane/kolekcja-one-world/"
        const val PRODUCT = "/pl-pl/produkty/produkty-meblowe/plyty-laminowane/kolekcja-one-world/plyta-wiorowa-laminowana-p2/"

        /** A WebP image (lossy VP8, 20 × 40 px). */
        val WEBP: ByteArray = Base64.getDecoder().decode(
            "UklGRm4AAABXRUJQVlA4IGIAAAAQBACdASoUACgAPm00lEgkIqIhJWmYgA2JYwCxHyrKgI+wsmpyqLz9oAD+2JnkSS38W8W8W3jf6u9yl39orlq1dv6o2inXcsf9U1pIWo+ur5EGOo8GmZH9een2LvYKjAAAAA==",
        )

        val D2840 = Item("D2840", "DĄB KRÓLEWSKI", "OW", "ONE Wood", "000000000010108019", dims = "1300 x 600 mm")
        val U190_SE = Item("U190", "CZARNY", "SE", "Drewno Jesionu", "000000000010108101", px = null)
        val U190_PE = Item("U190", "CZARNY", "PE", "Mat ", "000000000010108102", px = null)
        val D20240 = Item("D20240", "OASIS", "CX", "SenseSation", "000000000010523890", dims = "1400 x 2070 mm", px = 1200 to 820)
        val D3274 = Item("D3274", "BETON", "BS", "Biurowa", "000000000010108200", dims = "1300 x 1320 mm", px = 1200 to 1182)
        val K101 = Item("K101", "BIAŁY", "SE", "Drewno Jesionu", "000000000010108300", rapport = null)
        val D375 = Item("D375", "KLON NATURALNY", "SE", "Drewno Jesionu", "000000000010108400", dims = "1300 x 600 mm", px = 1200 to 554)
    }
}
