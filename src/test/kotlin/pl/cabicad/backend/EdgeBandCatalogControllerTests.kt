package pl.cabicad.backend

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
@Import(BoardCatalogControllerTests.FakeFetcher::class)
class EdgeBandCatalogControllerTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val bands: EdgeBandCatalogRepository,
    @Autowired private val boards: BoardCatalogRepository,
) {
    @Test
    fun `GET api edge-bands catalog - the base bands and the manufacturer's ones, before the first sync the 3 Egger ones`() {
        mockMvc.get("/api/edge-bands/catalog").andExpect {
            status { isOk() }
            jsonPath("$.types[0].id") { value(BuiltInBands.SYSTEM_TYPE) }
            jsonPath("$.types[1].id") { value(BuiltInBands.DECOR_TYPE) }
            // "Bazowe": the colours of the system boards, matched to them
            jsonPath("$.bands[?(@.id == 'band-white')].matchingBoardIds[0]") { value("system-white") }
            jsonPath("$.bands[?(@.id == 'band-black')].brand") { value(RAW_BRAND) }
            jsonPath("$.bands[?(@.id == 'egger-abs-h1145-st10')].matchingBoardIds[0]") { value("egger-h1145-st10") }
            jsonPath("$.bands[?(@.id == 'egger-abs-h1145-st10')].managed") { value("egger") }
            jsonPath("$.bands[?(@.id == 'egger-abs-h1145-st10')].thicknesses[0]") { doesNotExist() }
            jsonPath("$.bands[?(@.id == 'pcv-black')]") { isEmpty() }
            jsonPath("$.bands[?(@.brand == 'Spander')]") { isEmpty() }
        }
    }

    @Test
    fun `every band has a known type and matches only existing boards`() {
        val types = bands.catalog().types.map { it.id }.toSet()
        val boardIds = boards.catalog().boards.map { it.id }.toSet()
        for (b in bands.catalog().bands) {
            assertTrue(b.type in types, b.id)
            assertTrue(boardIds.containsAll(b.matchingBoardIds), b.id)
        }
    }

    @Test
    fun `texture is proxied for a band with a remote image, 404 otherwise`() {
        mockMvc.get("/api/edge-bands/egger-abs-w1000-st9/texture").andExpect {
            status { isOk() }
            content { bytes(byteArrayOf(1, 2, 3)) }
        }
        mockMvc.get("/api/edge-bands/pcv-black/texture").andExpect { status { isNotFound() } }
        mockMvc.get("/api/edge-bands/nope/thumbnail").andExpect { status { isNotFound() } }
    }
}
