package pl.cabicad.backend.models

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
class ModelAssetsTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
    @Autowired private val store: ModelAssetStore,
) {
    companion object {
        private val dir = Files.createTempDirectory("cabicad-models-test")

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("cabicad.data-dir") { dir.toString() }
        }

        /** A GLB with one triangle (or the JSON given), its data in the BIN chunk. */
        fun glb(json: String = TRIANGLE, bin: ByteArray = ByteArray(36)): ByteArray {
            val j = json.toByteArray().let { it + ByteArray((4 - it.size % 4) % 4) { 0x20 } }
            val b = bin + ByteArray((4 - bin.size % 4) % 4)
            val total = 12 + 8 + j.size + 8 + b.size
            val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(0x46546C67).putInt(2).putInt(total)
            buf.putInt(j.size).putInt(0x4E4F534A).put(j)
            buf.putInt(b.size).putInt(0x004E4942).put(b)
            return buf.array()
        }

        const val TRIANGLE = """{"asset":{"version":"2.0"},"buffers":[{"byteLength":36}],"bufferViews":[{"buffer":0,"byteLength":36}],
            "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3","min":[0,0,0],"max":[1,1,0]}],
            "meshes":[{"primitives":[{"attributes":{"POSITION":0}}]}],"nodes":[{"mesh":0},{"mesh":0}],"scenes":[{"nodes":[0,1]}]}"""
    }

    private fun upload(bytes: ByteArray) = mockMvc.post("/api/models/assets") {
        contentType = MediaType.APPLICATION_OCTET_STREAM
        content = bytes
    }

    @Test
    fun `a GLB is checked, kept once under its hash and served`() {
        val bytes = glb()
        val res = upload(bytes).andExpect { status { isOk() } }.andReturn().response.contentAsString
        val asset = mapper.readTree(res)
        val hash = asset["hash"].asText()
        assertEquals(64, hash.length)
        assertEquals(2, asset["triangles"].asInt()) // two nodes draw the triangle
        // the same bytes – the same file
        val again = mapper.readTree(upload(bytes).andReturn().response.contentAsString)
        assertEquals(hash, again["hash"].asText())
        assertEquals(1, store.all().count { it.hash == hash })
        val served = mockMvc.get("/api/models/assets/$hash.glb").andExpect {
            status { isOk() }
            header { string("Content-Type", "model/gltf-binary") }
        }.andReturn().response.contentAsByteArray
        assertTrue(served.contentEquals(bytes))
        // a picture (WebP header) next to it
        val webp = "RIFF".toByteArray() + ByteArray(4) + "WEBPVP8 ".toByteArray() + ByteArray(20)
        mockMvc.put("/api/models/assets/$hash/pictures/front") { content = webp; contentType = MediaType.APPLICATION_OCTET_STREAM }.andExpect { status { isOk() } }
        mockMvc.get("/api/models/assets/$hash/pictures/front").andExpect { status { isOk() }; header { string("Content-Type", "image/webp") } }
        mockMvc.put("/api/models/assets/$hash/pictures/front") { content = "GIF89a".toByteArray(); contentType = MediaType.APPLICATION_OCTET_STREAM }.andExpect { status { isBadRequest() } }
        mockMvc.put("/api/models/assets/$hash/pictures/top") { content = webp; contentType = MediaType.APPLICATION_OCTET_STREAM }.andExpect { status { isBadRequest() } }
        mockMvc.get("/api/models/assets/${"0".repeat(64)}.glb").andExpect { status { isNotFound() } }
    }

    @Test
    fun `files that are not a self-contained GLB are refused with the reason`() {
        fun reason(bytes: ByteArray) = mapper.readTree(upload(bytes).andExpect { status { isBadRequest() } }.andReturn().response.contentAsString)["message"].asText()
        assertTrue(reason("hello world, not a model".toByteArray()).contains("nie jest plik GLB"))
        assertTrue(reason(glb(TRIANGLE.replace("\"byteLength\":36}]", "\"byteLength\":36,\"uri\":\"model.bin\"}]"))).contains("zewnętrznych plików"))
        assertTrue(reason(glb(TRIANGLE.replace("\"asset\":{\"version\":\"2.0\"}", "\"asset\":{\"version\":\"2.0\"},\"extensionsRequired\":[\"KHR_draco_mesh_compression\"]"))).contains("Draco"))
        assertTrue(reason(glb(TRIANGLE.replace("\"asset\":{\"version\":\"2.0\"}", "\"asset\":{\"version\":\"2.0\"},\"extensionsRequired\":[\"VENDOR_magic\"]"))).contains("VENDOR_magic"))
        assertTrue(reason(glb("""{"asset":{"version":"2.0"},"meshes":[]}""")).contains("siatki"))
        val broken = glb().also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 99) }
        assertTrue(reason(broken).contains("uszkodzony"))
        // allowed: meshopt / quantization, an embedded data: image
        upload(glb(TRIANGLE.replace("\"asset\":{\"version\":\"2.0\"}", "\"asset\":{\"version\":\"2.0\"},\"extensionsRequired\":[\"EXT_meshopt_compression\",\"KHR_mesh_quantization\",\"KHR_materials_unlit\"],\"images\":[{\"uri\":\"data:image/png;base64,AAAA\"}]")))
            .andExpect { status { isOk() } }
    }

    @Test
    fun `the library refers to files, keeps its entries and changes only from this computer`() {
        val hash = mapper.readTree(upload(glb(TRIANGLE.replace("[1,1,0]", "[2,2,0]"))).andReturn().response.contentAsString)["hash"].asText()
        val entry = """{"asset":"$hash","name":"  Lodówka czarna ","category":"agd-duze","tags":["czarna","czarna","wolnostojąca"],"size":{"width":600,"height":1860,"depth":650},"bounds":[1,3.1,1.05],"front":5,"description":"Lodówka"}"""
        val added = mapper.readTree(mockMvc.post("/api/models/library") { contentType = MediaType.APPLICATION_JSON; content = entry }.andExpect { status { isOk() } }.andReturn().response.contentAsString)
        val id = added["id"].asText()
        assertEquals("Lodówka czarna", added["name"].asText())
        assertEquals(1, added["front"].asInt())
        assertEquals(listOf("czarna", "wolnostojąca"), added["tags"].map { it.asText() })
        assertEquals(2, added["triangles"].asInt())
        // the same file twice – refused
        mockMvc.post("/api/models/library") { contentType = MediaType.APPLICATION_JSON; content = entry }.andExpect { status { isBadRequest() } }
        // a file that is not there
        mockMvc.post("/api/models/library") { contentType = MediaType.APPLICATION_JSON; content = entry.replace(hash, "1".repeat(64)) }.andExpect { status { isBadRequest() } }
        // changes from another computer – forbidden; reading – open
        mockMvc.post("/api/models/library") { contentType = MediaType.APPLICATION_JSON; content = entry; with { it.remoteAddr = "192.168.1.20"; it } }.andExpect { status { isForbidden() } }
        mockMvc.post("/api/models/assets") { content = glb(); contentType = MediaType.APPLICATION_OCTET_STREAM; with { it.remoteAddr = "10.0.0.5"; it } }.andExpect { status { isForbidden() } }
        mockMvc.get("/api/models/library") { with { it.remoteAddr = "192.168.1.20"; it } }.andExpect { status { isOk() } }
        mockMvc.put("/api/models/library/$id") { contentType = MediaType.APPLICATION_JSON; content = entry.replace("Lodówka czarna", "Lodówka grafit") }.andExpect { status { isOk() } }
        assertEquals("Lodówka grafit", mapper.readTree(mockMvc.get("/api/models/library").andReturn().response.contentAsString).first { it["id"].asText() == id }["name"].asText())
        mockMvc.delete("/api/models/library/$id").andExpect { status { isOk() } }
        mockMvc.delete("/api/models/library/$id").andExpect { status { isNotFound() } }
        // cleanup: kept files stay, the others go (age 0 days)
        val other = mapper.readTree(upload(glb(TRIANGLE.replace("[1,1,0]", "[3,3,0]"))).andReturn().response.contentAsString)["hash"].asText()
        val res = mapper.readTree(mockMvc.post("/api/models/assets/cleanup") { contentType = MediaType.APPLICATION_JSON; content = """{"keep":["$hash"],"olderThanDays":0}""" }.andReturn().response.contentAsString)
        assertTrue(res["hashes"].map { it.asText() }.contains(other))
        assertTrue(store.find(hash) != null && store.find(other) == null)
    }
}
