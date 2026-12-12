package pl.cabicad.backend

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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
@Import(CatalogSyncControllerTests.NoSite::class)
class CatalogSyncControllerTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val sync: EggerCatalogSync,
    @Autowired private val kronospan: KronospanCatalogSync,
    @Autowired private val swissKrono: SwissKronoCatalogSync,
    @Autowired private val pfleiderer: PfleidererCatalogSync,
) {
    @TestConfiguration
    class NoSite {
        /** No network in tests: egger.com answers nothing. */
        @Bean
        @Primary
        fun noCatalogHttp() = CatalogHttp { null }
    }

    companion object {
        private val dir = Files.createTempDirectory("cabicad-sync-test")

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("cabicad.data-dir") { dir.toString() }
            registry.add("cabicad.catalog.egger-sync.request-delay-ms") { "0" }
            registry.add("cabicad.catalog.kronospan-sync.request-delay-ms") { "0" }
            registry.add("cabicad.catalog.swisskrono-sync.request-delay-ms") { "0" }
            registry.add("cabicad.catalog.pfleiderer-sync.request-delay-ms") { "0" }
        }
    }

    @Test
    fun `status, settings and a sync started by hand`() {
        mockMvc.get("/api/boards/catalog/sync").andExpect {
            status { isOk() }
            jsonPath("$[0].source") { value("egger") }
            jsonPath("$[1].source") { value("kronospan") }
            jsonPath("$[1].name") { value("Kronospan") }
            jsonPath("$[1].schedulerEnabled") { value(false) }
            jsonPath("$[1].schedulerEnv") { value("CABICAD_KRONOSPAN_SYNC") }
            jsonPath("$[2].source") { value("pfleiderer") }
            jsonPath("$[2].name") { value("Pfleiderer") }
            jsonPath("$[2].sourceUrl") { value("https://www.pfleiderer.com") }
            jsonPath("$[2].schedulerEnv") { value("CABICAD_PFLEIDERER_SYNC") }
            jsonPath("$[2].schedulerEnabled") { value(false) }
            jsonPath("$[3].source") { value("swisskrono") }
            jsonPath("$[3].name") { value("Swiss Krono") }
            jsonPath("$[3].sourceUrl") { value("https://www.swisskrono.com") }
            jsonPath("$[3].schedulerEnv") { value("CABICAD_SWISSKRONO_SYNC") }
            jsonPath("$[3].schedulerEnabled") { value(false) }
        }
        mockMvc.get("/api/boards/catalog/sync/nic").andExpect { status { isNotFound() } }
        mockMvc.get("/api/boards/catalog/sync/egger").andExpect {
            status { isOk() }
            jsonPath("$.source") { value("egger") }
            jsonPath("$.schedulerEnabled") { value(false) } // off while testing (build.gradle.kts)
            jsonPath("$.settings.enabled") { value(true) }
            jsonPath("$.settings.intervalDays") { value(7) }
            jsonPath("$.running") { value(false) }
        }
        mockMvc.put("/api/boards/catalog/sync/egger/settings") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"enabled":true,"intervalDays":120}"""
        }.andExpect { status { isBadRequest() } }
        mockMvc.put("/api/boards/catalog/sync/egger/settings") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"enabled":false,"intervalDays":14}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.settings.intervalDays") { value(14) }
        }
        assertTrue(Files.readString(dir.resolve("catalog-sync.json")).contains("14"))

        mockMvc.post("/api/boards/catalog/sync/egger").andExpect { status { isOk() } }
        for (i in 1..100) if (sync.status().running) Thread.sleep(50)
        val run = sync.status().lastRun!!
        assertFalse(run.ok)
        assertEquals("manual", run.trigger)
        assertTrue(run.message!!.contains("mapy strony"), run.message)

        // Kronospan: its own state file
        mockMvc.post("/api/boards/catalog/sync/kronospan").andExpect {
            status { isOk() }
            jsonPath("$.source") { value("kronospan") }
        }
        for (i in 1..100) if (kronospan.status().running) Thread.sleep(50)
        assertTrue(kronospan.status().lastRun!!.message!!.contains("mapy strony"), kronospan.status().lastRun!!.message)
        assertTrue(Files.exists(dir.resolve("catalog-sync-kronospan.json")))
        assertTrue(sync.status().lastRun!!.trigger == "manual")

        // Swiss Krono: its own state file too
        mockMvc.post("/api/boards/catalog/sync/swisskrono").andExpect { status { isOk() } }
        for (i in 1..100) if (swissKrono.status().running) Thread.sleep(50)
        assertTrue(swissKrono.status().lastRun!!.message!!.contains("Brak listy dekorów"), swissKrono.status().lastRun!!.message)
        assertTrue(Files.exists(dir.resolve("catalog-sync-swisskrono.json")))

        // Pfleiderer: its own state file too
        mockMvc.post("/api/boards/catalog/sync/pfleiderer").andExpect { status { isOk() } }
        for (i in 1..100) if (pfleiderer.status().running) Thread.sleep(50)
        assertTrue(pfleiderer.status().lastRun!!.message!!.contains("Brak strony płyty"), pfleiderer.status().lastRun!!.message)
        assertTrue(Files.exists(dir.resolve("catalog-sync-pfleiderer.json")))

        // from another computer – no
        mockMvc.post("/api/boards/catalog/sync/kronospan") { with { it.remoteAddr = "192.168.1.20"; it } }.andExpect { status { isForbidden() } }
    }
}
