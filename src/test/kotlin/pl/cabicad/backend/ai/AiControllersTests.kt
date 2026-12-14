package pl.cabicad.backend.ai

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.nio.file.Files

@SpringBootTest
@AutoConfigureMockMvc
class AiControllersTests(@Autowired private val mockMvc: MockMvc) {

    companion object {
        private val dir = Files.createTempDirectory("cabicad-ai-test")

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("cabicad.data-dir") { dir.toString() }
            // no network in tests: an address that refuses connections
            registry.add("cabicad.ai.openrouter.base-url") { "http://127.0.0.1:9" }
        }
    }

    @Test
    fun `settings - OpenRouter only, no key at first, the saved key never returned, the chats need it, the list and the test answer with a message`() {
        mockMvc.get("/api/settings/ai").andExpect {
            status { isOk() }
            jsonPath("$.openRouterKey.configured") { value(false) }
            jsonPath("$.openRouterModel") { value(AiSettingsService.OPENROUTER_DEFAULT_MODEL) }
            jsonPath("$.provider") { doesNotExist() }
            jsonPath("$.availableModels") { doesNotExist() }
            jsonPath("$.apiKeyHint") { doesNotExist() }
        }
        mockMvc.post("/api/ai/plan-chat") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"turns":[{"role":"user","text":"Pokój 4 na 3 m"}]}"""
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("not-configured") }
        }
        // the fields of the former direct Claude API are ignored
        mockMvc.put("/api/settings/ai") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"enabled":true,"model":"claude-sonnet-5-5","provider":"anthropic","apiKey":"sk-ant-api03-secret-value-abcd","openRouterModel":"openai/gpt-6.2-sol","openRouterApiKey":"sk-or-v1-secret-value-wxyz0000"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.openRouterModel") { value("openai/gpt-6.2-sol") }
            jsonPath("$.openRouterKey.hint") { value("sk-or-…0000") }
            jsonPath("$.openRouterKey.configured") { value(true) }
            jsonPath("$.openRouterApiKey") { doesNotExist() }
            jsonPath("$.apiKey") { doesNotExist() }
        }
        mockMvc.get("/api/settings/ai/openrouter/models").andExpect {
            status { isBadGateway() }
            jsonPath("$.message") { value(org.hamcrest.Matchers.containsString("OpenRouter")) }
        }
        mockMvc.post("/api/settings/ai/test") {
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect {
            status { isOk() }
            jsonPath("$.ok") { value(false) }
            jsonPath("$.message") { value(org.hamcrest.Matchers.containsString("OpenRouter")) }
        }
        // no connection to OpenRouter → 502 with a message
        mockMvc.post("/api/ai/plan-chat") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"turns":[{"role":"user","text":"Pokój 4 na 3 m"}]}"""
        }.andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("api-0") }
            jsonPath("$.message") { exists() }
        }
        mockMvc.post("/api/ai/plan-chat") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"turns":[{"role":"assistant"}]}"""
        }.andExpect { status { isBadRequest() } }
        mockMvc.put("/api/settings/ai") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"enabled":true,"openRouterModel":"bad id"}"""
        }.andExpect { status { isBadRequest() } }
        // another computer of the network: refused (the endpoints spend the owner's credits)
        mockMvc.post("/api/ai/plan-chat") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"turns":[{"role":"user","text":"Pokój 4 na 3 m"}]}"""
            with { it.remoteAddr = "192.168.1.20"; it }
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("forbidden") }
        }
        mockMvc.get("/api/settings/ai") { with { it.remoteAddr = "10.0.0.7"; it } }.andExpect { status { isForbidden() } }
        // the key removed again (the other tests expect none)
        mockMvc.put("/api/settings/ai") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"enabled":true,"openRouterApiKey":""}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.openRouterKey.configured") { value(false) }
        }
    }

    @Test
    fun `base context - text per assistant, a file checked before the screening, only from this computer`() {
        mockMvc.put("/api/settings/ai/context/furniture") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"Płyty 18 mm, plecy HDF 3 mm"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.text") { value("Płyty 18 mm, plecy HDF 3 mm") }
        }
        mockMvc.get("/api/settings/ai/context").andExpect {
            status { isOk() }
            jsonPath("$.furniture.text") { value("Płyty 18 mm, plecy HDF 3 mm") }
            jsonPath("$.plan.text") { value("") }
            jsonPath("$.limits.files") { value(AiContextService.MAX_FILES) }
        }
        mockMvc.put("/api/settings/ai/context/kuchnia") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"text":"x"}"""
        }.andExpect { status { isBadRequest() } }
        // refused before it is sent to the screening
        mockMvc.post("/api/settings/ai/context/furniture/files") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"a.docx","mediaType":"application/msword","data":"AAAA"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.message") { value(org.hamcrest.Matchers.containsString("PDF")) }
        }
        mockMvc.get("/api/settings/ai/context") { with { it.remoteAddr = "192.168.1.20"; it } }.andExpect { status { isForbidden() } }
    }
}
