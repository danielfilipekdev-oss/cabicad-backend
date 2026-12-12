package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync of the board catalog with egger.com – on pages built like the real ones, without the network. */
class EggerCatalogSyncTests {
    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    // ---- pages --------------------------------------------------------------------------------------------------

    @Test
    fun `decor page - code, name, grain, products and the board image with its real size`() {
        val decor = EggerPages.decor(page("H3332 ST10 Dąb Nebraska szary ", "Tak", boards = true, image = "8854541893662"), "H3332_10", PAGE + "H3332_10")
        assertNotNull(decor)
        assertEquals("H3332 ST10", decor.seriesCode)
        assertEquals("Dąb Nebraska szary", decor.name)
        assertTrue(decor.grainMatters)
        assertTrue(EggerPages.BOARDS in decor.products)
        assertTrue("PG_EDGING" in decor.products)
        // the board scan (2 311 × 1 300 mm), not the decor detail (297 × 167 mm) nor the image without a size
        assertEquals(EggerImage("https://cdn.egger.com/img/pim/1/8854541893662/original.png", 1300.0, 2311.0), decor.boardImage)
        assertEquals(
            "https://cdn.egger.com/img/pim/1/8854541893662/original.jpg?width=1024&srcext=png",
            EggerPages.downloadUrl(decor.boardImage!!.url, 1024),
        )
    }

    @Test
    fun `decor page - not directional, plain colours without the fact, a title without the code`() {
        val nie = EggerPages.decor(page("F186 ST9 Beton Chicago jasnoszary", "Nie", boards = true), "F186_9", PAGE)!!
        assertFalse(nie.grainMatters)
        val uni = EggerPages.decor(page("U156 ST9 Beż piaskowy", null, boards = true), "U156_9", PAGE)!!
        assertFalse(uni.grainMatters)
        assertEquals("U156 ST9", uni.seriesCode)
        val wood = EggerPages.decor(page("Dąb bez kodu", null, boards = false), "H1180_37", PAGE)!!
        assertTrue(wood.grainMatters)
        assertEquals("H1180 ST37", wood.seriesCode)
        assertEquals("Dąb bez kodu", wood.name)
        assertFalse(EggerPages.BOARDS in wood.products)
        assertNull(EggerPages.decor("<html><body><p>nic</p></body></html>", "H1_1", PAGE))
    }

    @Test
    fun `sitemap - only the decor sitemaps and the Polish decor pages, each decor once`() {
        val index = """<?xml version='1.0' encoding='UTF-8'?><sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
            <sitemap><loc>https://www.egger.com/sitemap/s/cmsmui-0.xml</loc></sitemap>
            <sitemap><loc>https://www.egger.com/sitemap/s/pimedp-0.xml</loc><lastmod>2026-10-23T08:06:29Z</lastmod></sitemap>
            </sitemapindex>"""
        assertEquals(listOf("/sitemap/s/pimedp-0.xml"), EggerPages.decorSitemaps(index))
        val pages = EggerPages.decorPages(
            sitemap("https://www.egger.com", "U646_9", "H3332_10", "U646_9", "zły klucz") +
                """<url><loc>https://www.egger.com/de/moebel-innenausbau/dekore/H1145_10?lci=x</loc></url>""",
            COUNTRY,
        )
        assertEquals(listOf("U646_9", "H3332_10"), pages.keys.toList())
        assertEquals("${COUNTRY}U646_9?lci=a0", pages["U646_9"])
    }

    @Test
    fun `robots - disallow, the longer allow wins, crawl-delay, our own group`() {
        val rules = RobotsRules.parse("User-agent: *\nDisallow: /pl/\nAllow: /pl/meble-i-aranzacja-wnetrz/\nCrawl-delay: 3\n")
        assertFalse(rules.allowed("/pl/inne"))
        assertTrue(rules.allowed(COUNTRY + "H3332_10?lci=x"))
        assertTrue(rules.allowed("/sitemap/index.xml"))
        assertEquals(3000, rules.crawlDelayMs)
        val ours = RobotsRules.parse("User-agent: *\nDisallow:\n\nUser-agent: CabiCAD\nDisallow: /*dekory/\n")
        assertFalse(ours.allowed(COUNTRY + "H3332_10"))
        assertTrue(RobotsRules.parse(null).allowed("/"))
        assertTrue(RobotsRules.parse("User-agent: *\nDisallow:\n").allowed("/pl/"))
    }

    // ---- the sync -----------------------------------------------------------------------------------------------

    @Test
    fun `first sync adds the boards with textures, the next one changes nothing and downloads nothing`() {
        val site = Site()
        site.decor("H3332_10", "H3332 ST10 Dąb Nebraska szary", "Tak", image = "100", png = png(400, 200))
        site.decor("U156_9", "U156 ST9 Beż piaskowy", null, image = "200", png = png(100, 220))
        site.decor("H9999_1", "H9999 ST1 Tylko laminat", "Tak", boards = false, edging = false)
        val (store, sync) = setup(site)

        sync.sync("manual")
        val first = sync.status().lastRun!!
        assertTrue(first.ok, first.toString())
        assertEquals(3, first.found)
        assertEquals(2, first.added)
        assertEquals(2, first.bandsAdded)
        assertEquals(1, first.skipped)
        assertEquals(2, first.images)
        assertNotNull(sync.status().lastSuccessAt)

        val oak = store.findBoard("egger-h3332-st10")!!
        assertEquals("Egger", oak.brand)
        assertEquals("CHIPBOARD", oak.type)
        assertEquals("H3332 ST10", oak.seriesCode)
        assertEquals("Dąb Nebraska szary", oak.name)
        assertTrue(oak.grainMatters)
        assertEquals("egger", oak.managed)
        assertEquals(emptyList<Double>(), oak.thicknesses, "Egger does not publish the thicknesses – none")
        assertTrue(oak.textureUrl!!.startsWith(StoredBoardCatalogRepository.LOCAL_PREFIX))
        // a wide scan is turned upright: short side 1 300 mm from the page, the long one from the proportions (2:1)
        assertEquals(TextureSize(1300.0, 2600.0), oak.textureSize)
        val texture = ImageIO.read(store.textureBytes("egger-h3332-st10")!!.inputStream())
        assertTrue(texture.height > texture.width)
        assertEquals("egger-u156-st9", store.catalog().boards.single { it.seriesCode == "U156 ST9" }.id)
        assertFalse(store.findBoard("egger-u156-st9")!!.grainMatters)
        assertNull(store.findBoard("egger-h9999-st1"))
        // the edge band of the decor: the same texture, matched to the board, no thicknesses / widths
        val band = store.findBand("egger-abs-h3332-st10")!!
        assertEquals("H3332 ST10", band.seriesCode)
        assertEquals(BuiltInBands.DECOR_TYPE, band.type)
        assertEquals(listOf("egger-h3332-st10"), band.matchingBoardIds)
        assertEquals(oak.textureUrl, band.textureUrl)
        assertTrue(band.thicknesses.isEmpty() && band.widths.isEmpty())
        assertEquals("egger", band.managed)

        val requests = site.requests.size
        sync.sync("schedule")
        val second = sync.status().lastRun!!
        assertTrue(second.ok)
        assertEquals(0, second.added)
        assertEquals(2, second.unchanged)
        assertEquals(2, second.bandsUnchanged)
        assertEquals(0, second.images)
        assertEquals("schedule", second.trigger)
        assertTrue(site.requests.drop(requests).none { "/img/" in it }, "no images downloaded again")
    }

    @Test
    fun `a new name or image comes with the next sync, a decor only as an edge band, edging dropped - the band discontinued`() {
        val site = Site()
        site.decor("H3332_10", "H3332 ST10 Dąb Nebraska szary", "Tak", image = "100", png = png(200, 400))
        site.decor("U999_1", "U999 ST1 Czarny", null, boards = false, image = "300", png = png(100, 200))
        val (store, sync) = setup(site)
        sync.sync("manual")
        val before = store.findBoard("egger-h3332-st10")!!
        assertNull(store.findBoard("egger-u999-st1"), "not a board")
        val black = store.findBand("egger-abs-u999-st1")!!
        assertTrue(black.matchingBoardIds.isEmpty() && black.textureUrl!!.startsWith(StoredBoardCatalogRepository.LOCAL_PREFIX))

        site.decor("H3332_10", "H3332 ST10 Dąb Nebraska szary nowy", "Tak", image = "101", png = png(200, 400, Color.BLUE))
        site.decor("U999_1", "U999 ST1 Czarny", null, boards = false, edging = false, image = "300", png = png(100, 200))
        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertEquals(1, run.updated)
        assertEquals(1, run.bandsUpdated)
        assertEquals(1, run.images)
        assertEquals(1, run.skipped)
        assertEquals(1, run.bandsDiscontinued)
        val after = store.findBoard("egger-h3332-st10")!!
        assertEquals("Dąb Nebraska szary nowy", after.name)
        assertTrue(after.textureUrl != before.textureUrl, "a new texture file")
        assertEquals(after.textureUrl, store.findBand("egger-abs-h3332-st10")!!.textureUrl, "one file for the board and the band")
        assertTrue(store.findBand("egger-abs-u999-st1")!!.discontinued, "the band kept, marked")
        assertEquals(2, Files.list(dataDir(store).resolve("board-textures")).count(), "the old texture of H3332 removed, U999's kept")
    }

    @Test
    fun `the decors before the first sync are taken over, those not on the site marked as gone`() {
        val site = Site()
        site.decor("H1145_10", "H1145 ST10 Dąb Bardolino naturalny", "Tak", image = "300", png = png(100, 200))
        site.decor("H1180_37", "H1180 ST37 Dąb Halifax naturalny", "Tak")
        val (store, sync) = setup(site)
        assertEquals(listOf("egger-abs-f186-st9", "egger-abs-h1145-st10", "egger-abs-w1000-st9"), store.bandCatalog().bands.filter { it.managed != null }.map { it.id }.sorted())

        sync.sync("manual")
        val run = sync.status().lastRun!!
        assertEquals(1, run.added)
        assertEquals(1, run.updated)
        assertEquals(1, run.bandsUpdated)
        assertEquals(2, run.discontinued)
        assertEquals(2, run.bandsDiscontinued)
        val bardolino = store.findBoard("egger-h1145-st10")!!
        assertEquals("egger", bardolino.managed)
        assertTrue(bardolino.textureUrl!!.startsWith(StoredBoardCatalogRepository.LOCAL_PREFIX) && !bardolino.discontinued)
        assertEquals(listOf("egger-h1145-st10"), store.findBand("egger-abs-h1145-st10")!!.matchingBoardIds)
        assertTrue(store.findBoard("egger-w1000-st9")!!.discontinued && store.findBand("egger-abs-w1000-st9")!!.discontinued)
        assertEquals(1, store.catalog().boards.count { it.seriesCode == "H1180 ST37" })
    }

    @Test
    fun `a decor gone from the site is marked, not removed - and it can be deleted then`() {
        val site = Site()
        site.decor("H3332_10", "H3332 ST10 Dąb Nebraska szary", "Tak")
        site.decor("U156_9", "U156 ST9 Beż piaskowy", null)
        val (store, sync) = setup(site)
        sync.sync("manual")
        site.remove("U156_9")
        sync.sync("manual")
        assertEquals(1, sync.status().lastRun!!.discontinued)
        assertTrue(store.findBoard("egger-u156-st9")!!.discontinued)
        assertFalse(store.findBoard("egger-h3332-st10")!!.discontinued)

        // back in the offer – back in the catalog
        site.decor("U156_9", "U156 ST9 Beż piaskowy", null)
        sync.sync("manual")
        assertFalse(store.findBoard("egger-u156-st9")!!.discontinued)

        site.remove("U156_9")
        sync.sync("manual")
        assertTrue(store.findBoard("egger-u156-st9")!!.discontinued, "never deleted")
        assertTrue(store.findBand("egger-abs-u156-st9")!!.discontinued)
    }

    @Test
    fun `failures - robots txt, no sitemap, too many pages unreadable (nothing marked as gone)`() {
        val site = Site()
        for (i in 1..12) site.decor("H${1000 + i}_10", "H${1000 + i} ST10 Dąb $i", "Tak")
        val (store, sync) = setup(site)
        sync.sync("manual")
        assertEquals(12, store.catalog().boards.count { it.managed == "egger" && !it.discontinued })

        site.robots = "User-agent: *\nDisallow: /pl/\n"
        val requests = site.requests.size
        sync.sync("manual")
        val robots = sync.status().lastRun!!
        assertFalse(robots.ok)
        assertTrue(robots.message!!.contains("robots.txt"))
        assertEquals(listOf("$BASE/robots.txt"), site.requests.drop(requests))
        site.robots = null

        site.broken += (1..10).map { "H${1000 + it}_10" }
        site.remove("H1011_10")
        sync.sync("manual")
        val broken = sync.status().lastRun!!
        assertFalse(broken.ok)
        assertEquals(10, broken.failed)
        assertTrue(broken.errors.isNotEmpty())
        assertFalse(store.findBoard("egger-h1011-st10")!!.discontinued)
        // a failed run does not count as the last success – the scheduler tries again (after 6 h)
        assertTrue(sync.status().lastSuccessAt!!.isBefore(broken.startedAt))

        site.index = false
        sync.sync("manual")
        assertTrue(sync.status().lastRun!!.message!!.contains("mapy strony"))
    }

    @Test
    fun `settings and status - interval checked, kept in the data dir`() {
        val (store, sync) = setup(Site(), scheduler = true)
        assertEquals(CatalogSyncSettings(enabled = true, intervalDays = 7), sync.status().settings)
        assertNotNull(sync.status().nextRunAt)
        assertThrows<CatalogRequestException> { sync.updateSettings(CatalogSyncSettings(true, 0)) }
        sync.updateSettings(CatalogSyncSettings(false, 14))
        assertNull(sync.status().nextRunAt)
        val again = EggerCatalogSync(store, Site(), mapper, dataDir(store).toString(), true, BASE, IMAGES, COUNTRY, 0, 1024)
        assertEquals(CatalogSyncSettings(false, 14), again.status().settings)
        again.runIfDue() // automatic syncs off – nothing starts
        assertFalse(again.status().running)
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private val dirs = mutableMapOf<StoredBoardCatalogRepository, Path>()

    private fun setup(site: Site, scheduler: Boolean = false): Pair<StoredBoardCatalogRepository, EggerCatalogSync> {
        val dir = Files.createTempDirectory("cabicad-egger-sync")
        val store = StoredBoardCatalogRepository(mapper, dir.toString())
        dirs[store] = dir
        return store to EggerCatalogSync(store, site, mapper, dir.toString(), scheduler, BASE, IMAGES, COUNTRY, 0, 1024)
    }

    private fun dataDir(store: StoredBoardCatalogRepository) = dirs.getValue(store)

    /** egger.com as a map of URLs: robots.txt, the sitemap index, one decor sitemap, decor pages and images. */
    private class Site : CatalogHttp {
        val requests = mutableListOf<String>()
        var robots: String? = null
        var index = true
        val broken = mutableSetOf<String>()
        private val pages = LinkedHashMap<String, String>()
        private val images = mutableMapOf<String, ByteArray>()

        fun decor(key: String, title: String, directional: String?, boards: Boolean = true, image: String? = null, png: ByteArray? = null, edging: Boolean = true) {
            pages[key] = page(title, directional, boards, image, host = IMAGES_URL, edging = edging)
            if (image != null && png != null) images[image] = png
        }

        fun remove(key: String) {
            pages.remove(key)
        }

        override fun get(url: String): ByteArray? {
            requests += url
            val text = when {
                url == "$BASE/robots.txt" -> robots
                url == "$BASE/sitemap/index.xml" -> if (index) """<sitemapindex><sitemap><loc>https://www.egger.com/sitemap/s/pimedp-0.xml</loc></sitemap></sitemapindex>""" else null
                url == "$BASE/sitemap/s/pimedp-0.xml" -> sitemap("https://www.egger.com", *pages.keys.toTypedArray())
                url.startsWith(BASE + COUNTRY) -> {
                    val key = url.removePrefix(BASE + COUNTRY).substringBefore('?')
                    if (key in broken) throw CatalogHttpException("HTTP 500")
                    pages[key]
                }
                url.startsWith("$IMAGES_URL/img/pim/1/") -> return images[url.removePrefix("$IMAGES_URL/img/pim/1/").substringBefore('/')]
                else -> null
            }
            return text?.toByteArray()
        }
    }

    companion object {
        const val BASE = "https://egger.test"
        const val IMAGES = "cdn.egger.com"
        const val IMAGES_URL = "https://cdn.egger.com"
        const val COUNTRY = "/pl/meble-i-aranzacja-wnetrz/dekory/"
        const val PAGE = "https://www.egger.com$COUNTRY"

        fun sitemap(host: String, vararg keys: String) =
            """<?xml version='1.0' encoding='UTF-8'?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">""" +
                keys.withIndex().joinToString("") { (i, key) ->
                    """<url><loc>$host/de/moebel-innenausbau/dekore/$key?lci=b$i</loc><changefreq>monthly</changefreq></url>""" +
                        """<url><loc>$host$COUNTRY$key?lci=a$i</loc><changefreq>monthly</changefreq></url>"""
                } + "</urlset>"

        /** A decor page as egger.com renders it (the parts the sync reads). */
        fun page(title: String, directional: String?, boards: Boolean, image: String? = null, host: String = IMAGES_URL, edging: Boolean = true): String {
            val fact = if (directional != null) {
                """<li class="flex flex-row" data-track-component="Fact"> <span>Dekor ułożony kierunkowo</span> <span class="ml-4">$directional</span> </li>"""
            } else {
                """<li data-track-component="Fact">NCS S2005-Y40R</li><li data-track-component="Fact">RAL -</li>"""
            }
            fun stage(id: String, size: String?) = """
                <div data-egger-swiper-slide-items=""><div><egger-imagemediastageelement class="image-media-slider-element">
                <div class="aspect-w-4"><picture><source type="image/webp" srcset="$host/img/pim/1/$id/AR_16_9.webp?width=1440&amp;srcext=png 1x">
                <img src="$host/img/pim/1/$id/original.png"></picture></div>
                <a class="egger-lightbox" href="$host/img/pim/1/$id/original.jpg?width=768&amp;srcext=png"></a>
                ${if (size != null) """<div class="absolute right-5 bottom-5"> <p>$size</p> </div>""" else ""}
                </egger-imagemediastageelement></div></div>"""
            val products = listOfNotNull(if (edging) "PG_EDGING" else null, "PG_LAMINATES", if (boards) "PG_MELAMINFACEDBOARDS" else null).joinToString("") {
                """<a href="https://edc-availability.egger.services/?country=pl&amp;language=pl&amp;decor=X&amp;producttype=$it">$it</a>"""
            }
            val stages = if (image != null) {
                stage("detail-$image", "(około 297 x 167 mm)") + stage(image, "(około 2.311 x 1.300 mm)") + stage("room-$image", null)
            } else ""
            return """<!DOCTYPE html><html lang="pl"><head><title>$title</title></head><body>
                <h1 class="pt-3 pb-6">$title</h1>$stages<ul>$fact</ul>$products</body></html>"""
        }

        fun png(width: Int, height: Int, color: Color = Color(0x8b, 0x6b, 0x4b)): ByteArray {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            g.color = color
            g.fillRect(0, 0, width, height)
            g.color = Color.WHITE
            g.fillRect(0, 0, width, 4) // a stripe along the top – a wide image has it on its right side after turning
            g.dispose()
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }
    }
}
