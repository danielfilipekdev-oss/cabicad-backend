package pl.cabicad.backend

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
@Import(BoardCatalogControllerTests.FakeFetcher::class)
class BoardCatalogControllerTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val repository: StoredBoardCatalogRepository,
    @Autowired private val mapper: ObjectMapper,
) {
    @TestConfiguration
    class FakeFetcher {
        /** No network in tests: every texture is a 3-byte "PNG". */
        @Bean
        @Primary
        fun fakeTextureFetcher() = TextureFetcher { TextureImage(byteArrayOf(1, 2, 3), "image/png") }
    }

    companion object {
        private val dir = Files.createTempDirectory("cabicad-catalog-test")

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("cabicad.data-dir") { dir.toString() }
        }

        /** A PNG: the left half red, the right half blue. */
        fun halves(width: Int, height: Int): ByteArray {
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            g.color = Color.RED
            g.fillRect(0, 0, width / 2, height)
            g.color = Color.BLUE
            g.fillRect(width / 2, 0, width - width / 2, height)
            g.dispose()
            return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        }

        fun decor(key: String, code: String, name: String, thicknesses: List<Double>? = null) =
            SyncedDecor("egger:$key", "Egger", "CHIPBOARD", code, name, true, "https://cdn.egger.com/img/pim/1/$key/original.png", "egger.com – synchronizacja", thicknesses)
    }

    @Test
    fun `GET api boards catalog - types, the base boards and only the manufacturers' decors`() {
        mockMvc.get("/api/boards/catalog").andExpect {
            status { isOk() }
            jsonPath("$.defaultBoardId") { value(DEFAULT_BOARD_ID) }
            jsonPath("$.rawBrand") { value(RAW_BRAND) }
            jsonPath("$.types[0].id") { value("CHIPBOARD") }
            jsonPath("$.boards[?(@.id == 'egger-h1145-st10')].seriesCode") { value("H1145 ST10") }
            jsonPath("$.boards[?(@.id == 'egger-h1145-st10')].managed") { value("egger") }
            jsonPath("$.boards[?(@.id == 'egger-h1145-st10')].thicknesses[0]") { doesNotExist() }
            jsonPath("$.boards[?(@.id == 'egger-h1145-st10')].editable") { doesNotExist() }
            jsonPath("$.boards[?(@.brand == 'Kronospan')]") { isEmpty() }
            jsonPath("$.boards[?(@.id == 'raw-mdf')]") { isEmpty() }
            // "Bazowe": the system boards (18 mm, any thickness), HDF white / raw 3 mm
            jsonPath("$.boards[?(@.id == 'system-black')].group") { value(BuiltInBoards.GROUP_SYSTEM) }
            jsonPath("$.boards[?(@.id == 'system-black')].defaultThickness") { value(18.0) }
            jsonPath("$.boards[?(@.id == 'system-black')].thicknesses[0]") { doesNotExist() }
            jsonPath("$.boards[?(@.id == 'hdf-white')].thicknesses[0]") { value(3.0) }
            jsonPath("$.boards[?(@.id == 'raw-hdf')].group") { value(BuiltInBoards.GROUP_HDF) }
        }
    }

    @Test
    fun `the decors before the first sync - 3 Egger, no thicknesses (Egger does not publish them)`() {
        val boards = BuiltInBoards.SEED
        assertEquals(3, boards.size)
        assertTrue(boards.all { it.brand == "Egger" && it.thicknesses.isEmpty() && it.textureUrl != null && it.textureSize != null })
        assertEquals(boards.map { it.id }.toSet(), BuiltInBoards.SEED_KEYS.keys)
        val types = BuiltInBoards.TYPES.map { it.id }.toSet()
        assertTrue((BuiltInBoards.RAW + boards).all { it.type in types })
        assertTrue(repository.catalog().boards.any { it.id == DEFAULT_BOARD_ID && it.brand == RAW_BRAND && it.managed == null })
    }

    @Test
    fun `texture and thumbnail - proxied for a decor before the sync, local for a synced one, 404 for raw boards`() {
        mockMvc.get("/api/boards/egger-w1000-st9/texture").andExpect {
            status { isOk() }
            content { contentType("image/png") }
            content { bytes(byteArrayOf(1, 2, 3)) }
        }
        mockMvc.get("/api/boards/unknown/texture").andExpect { status { isNotFound() } }
        mockMvc.get("/api/boards/$DEFAULT_BOARD_ID/texture").andExpect { status { isNotFound() } }
        // the fake "PNG" is no image – no thumbnail of it
        mockMvc.get("/api/boards/egger-w1000-st9/thumbnail").andExpect { status { isBadGateway() } }
        mockMvc.get("/api/boards/$DEFAULT_BOARD_ID/thumbnail").andExpect { status { isNotFound() } }

        // a synced decor: its texture made by the sync, 1024 × 2048 – the thumbnail 80 × 160
        val image = TextureImages.prepare(halves(1024, 2048), false, StoredBoardCatalogRepository.MAX_SIDE)
        repository.applySynced(listOf(decor("H3303_10", "H3303 ST10", "Dąb Hamilton naturalny") to SyncedImage(TextureImages.jpeg(image), TextureSize(1300.0, 2600.0), "#7f0080")))
        val model = repository.findBoard("egger-h3303-st10")!!
        assertTrue(model.textureUrl!!.startsWith("local:egger-h3303-st10-"))
        val bytes = mockMvc.get("/api/boards/egger-h3303-st10/texture").andExpect {
            status { isOk() }
            content { contentType(MediaType.IMAGE_JPEG) }
            header { string("Cache-Control", "max-age=2592000") }
        }.andReturn().response.contentAsByteArray
        assertEquals(1024 to 2048, ImageIO.read(ByteArrayInputStream(bytes)).let { it.width to it.height })
        val thumb = mockMvc.get("/api/boards/egger-h3303-st10/thumbnail").andExpect {
            status { isOk() }
            content { contentType(MediaType.IMAGE_JPEG) }
        }.andReturn().response.contentAsByteArray
        val small = ImageIO.read(ByteArrayInputStream(thumb))
        assertEquals(80 to 160, small.width to small.height)
        assertTrue(Color(small.getRGB(20, 80)).red > 200)
    }

    @Test
    fun `no editing by hand - the former catalog endpoints are gone, the sync only from this computer`() {
        mockMvc.put("/api/boards/catalog/boards/egger-w980-st2") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"brand":"Egger","type":"CHIPBOARD","seriesCode":"W980 ST2","name":"Biały","grainMatters":false,"thicknesses":[18]}"""
        }.andExpect { status { is4xxClientError() } }
        mockMvc.delete("/api/boards/catalog/boards/egger-w1000-st9").andExpect { status { is4xxClientError() } }
        mockMvc.put("/api/boards/catalog/boards/egger-w1000-st9/texture").andExpect { status { is4xxClientError() } }
        assertNull(repository.findBoard("egger-w980-st2"))
        assertNotNull(repository.findBoard("egger-w1000-st9"))
        mockMvc.post("/api/boards/catalog/sync/egger") { with { it.remoteAddr = "192.168.1.20"; it } }.andExpect {
            status { isForbidden() }
            jsonPath("$.message") { value("Synchronizację płyt można uruchamiać i ustawiać tylko z komputera, na którym działa backend (cabicad.catalog.allow-remote).") }
        }
        mockMvc.get("/api/boards/catalog") { with { it.remoteAddr = "10.0.0.7"; it } }.andExpect { status { isOk() } }
    }

    @Test
    fun `an older catalog file - only the manufacturers' decors stay, the typical thicknesses dropped, a broken file put aside`() {
        val own = Files.createTempDirectory("cabicad-catalog-old")
        val textures = Files.createDirectories(own.resolve("board-textures"))
        Files.write(textures.resolve("moja-plyta-abc.jpg"), byteArrayOf(1, 2, 3))
        Files.write(textures.resolve("egger-h3332-st10-def.jpg"), byteArrayOf(4, 5, 6))
        // as the previous versions wrote it: an example of Kronospan, the user's own decor, a synced decor with the
        // typical thicknesses, an example Egger decor not synced yet
        val old = StoredBoardCatalog(
            boards = listOf(
                StoredBoard("kronospan-k003-pw", "Kronospan", "CHIPBOARD", "K003 PW", "Dąb Craft złoty", true, listOf(18.0), "#c39a73"),
                StoredBoard("moja-plyta", "Pfleiderer", "CHIPBOARD", "R1 ST1", "Moja", false, listOf(18.0), "#ffffff", textureFile = "moja-plyta-abc.jpg"),
                StoredBoard("egger-h3332-st10", "Egger", "CHIPBOARD", "H3332 ST10", "Dąb Nebraska szary", true, listOf(8.0, 18.0, 38.0), "#5f554b",
                    textureFile = "egger-h3332-st10-def.jpg", syncKey = "egger:H3332_10"),
                StoredBoard("egger-w1000-st9", "Egger", "CHIPBOARD", "W1000 ST9", "Biały Premium", false, listOf(8.0, 16.0, 18.0, 25.0), "#f9faf2"),
            ),
        )
        Files.write(own.resolve("board-catalog.json"), mapper.writeValueAsBytes(old))
        val a = StoredBoardCatalogRepository(mapper, own.toString())
        val ids = a.catalog().boards.filter { it.managed != null }.map { it.id }
        assertEquals(listOf("egger-h3332-st10", "egger-w1000-st9"), ids)
        assertTrue(a.catalog().boards.filter { it.managed != null }.all { it.thicknesses.isEmpty() })
        assertEquals("egger:W1000_9", a.synced("egger:W1000_9")?.syncKey)
        assertFalse(Files.exists(textures.resolve("moja-plyta-abc.jpg")), "the removed decor's image deleted")
        assertTrue(Files.exists(textures.resolve("egger-h3332-st10-def.jpg")))
        // written back – a new instance reads the same
        val b = StoredBoardCatalogRepository(mapper, own.toString())
        assertNull(b.findBoard("kronospan-k003-pw"))
        assertNull(b.findBoard("moja-plyta"))
        assertEquals("H3332 ST10", b.findBoard("egger-h3332-st10")?.seriesCode)

        Files.writeString(own.resolve("board-catalog.json"), "{ nie json")
        val c = StoredBoardCatalogRepository(mapper, own.toString())
        assertNotNull(c.findBoard("egger-h1145-st10"), "started again from the Egger decors")
        assertTrue(Files.list(own).use { files -> files.anyMatch { it.fileName.toString().startsWith("board-catalog.json.broken-") } })
    }

    @Test
    fun `thicknesses - a thickness the manufacturer leaves out is discontinued, one coming back is not, an unpublished list keeps a known one`() {
        val own = Files.createTempDirectory("cabicad-catalog-thick")
        val store = StoredBoardCatalogRepository(mapper, own.toString())
        store.applySynced(listOf(decor("H1_1", "H1 ST1", "Dąb", listOf(18.0, 8.0, 25.0)) to null))
        assertEquals(listOf(8.0, 18.0, 25.0), store.findBoard("egger-h1-st1")!!.thicknesses)
        store.applySynced(listOf(decor("H1_1", "H1 ST1", "Dąb", listOf(8.0, 25.0)) to null))
        store.findBoard("egger-h1-st1")!!.let {
            assertEquals(listOf(8.0, 25.0), it.thicknesses)
            assertEquals(listOf(18.0), it.discontinuedThicknesses)
        }
        // not published this time – the known list stays as it was
        assertEquals(listOf(SyncChanges(SyncChange.UNCHANGED, null)), store.applySynced(listOf(decor("H1_1", "H1 ST1", "Dąb", null) to null)))
        store.applySynced(listOf(decor("H1_1", "H1 ST1", "Dąb", listOf(8.0, 18.0)) to null))
        store.findBoard("egger-h1-st1")!!.let {
            assertEquals(listOf(8.0, 18.0), it.thicknesses)
            assertEquals(listOf(25.0), it.discontinuedThicknesses, "18 back, 25 gone")
        }
        // a decor whose thicknesses were never the manufacturer's: nothing discontinued when a list comes
        assertEquals(Triple(listOf(16.0), true, emptyList<Double>()), StoredBoardCatalogRepository.thicknessesOf(listOf(8.0, 18.0), false, null, listOf(16.0)))
    }
}
