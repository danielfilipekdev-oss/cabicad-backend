package pl.cabicad.backend.models

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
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
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** fal.ai mocked: the catalog with schemas, prices, the CDN upload, the queue (queued → running → completed), the GLB. */
@SpringBootTest
@AutoConfigureMockMvc
class FalTests(
    @Autowired private val mockMvc: MockMvc,
    @Autowired private val mapper: ObjectMapper,
    @Autowired private val store: ModelAssetStore,
) {
    companion object {
        private val dir = Files.createTempDirectory("cabicad-fal-test")
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val base get() = "http://127.0.0.1:${server.address.port}"
        val requests = CopyOnWriteArrayList<String>()
        val bodies = ConcurrentHashMap<String, String>()
        val polls = AtomicInteger()
        @Volatile var fail = false

        private val TRIPO_SCHEMA = """{"paths":{"/tripo3d/h3.1/image-to-3d":{"post":{"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/TripoInput"}}}}}}},
            "components":{"schemas":{"TripoInput":{"properties":{"image_url":{"type":"string"},"face_limit":{"type":"integer","minimum":1000,"maximum":2000000},
            "texture":{"type":"boolean"},"pbr":{"type":"boolean"},"texture_quality":{"enum":["standard","detailed"]},"geometry_quality":{"enum":["standard","detailed"]},"model_seed":{"type":"integer"}}}}}}"""
        private val RODIN_SCHEMA = """{"paths":{"/fal-ai/hyper3d/rodin/v2":{"post":{"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/RodinInput"}}}}}}},
            "components":{"schemas":{"RodinInput":{"properties":{"prompt":{"type":"string"},"input_image_urls":{"type":"array","items":{"type":"string"},"maxItems":5},
            "material":{"enum":["PBR","Shaded","All"]},"quality_mesh_option":{"enum":["4K Quad","2K Triangle","20K Triangle","150K Triangle","500K Triangle"]},"bbox_condition":{"type":"array"},"seed":{"type":"integer"}}}}}}"""
        private val MESHY_SCHEMA = """{"paths":{"/meshy/v7.1/image-to-3d":{"post":{"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/MeshyInput"}}}}}}},
            "components":{"schemas":{"MeshyInput":{"properties":{"image_url":{"type":"string"},"texture_prompt":{"type":"string"},"target_polycount":{"type":"integer","minimum":100,"maximum":300000},"enable_pbr":{"type":"boolean"}}}}}}"""

        private fun reply(ex: HttpExchange, code: Int, body: String, type: String = "application/json") {
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", type)
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        init {
            server.createContext("/") { ex ->
                val path = ex.requestURI.path
                val body = ex.requestBody.readAllBytes()
                requests += "${ex.requestMethod} ${ex.requestURI} ${ex.requestHeaders.getFirst("Authorization") ?: ""}"
                when {
                    path == "/v1/models/pricing" -> reply(ex, 200, """{"prices":[{"endpoint_id":"tripo3d/h3.1/image-to-3d","unit_price":0.01,"unit":"credits","currency":"USD"},
                        {"endpoint_id":"meshy/v7.1/image-to-3d","unit_price":0.8,"unit":"generations","currency":"USD"}],"has_more":false}""")
                    // like fal: few models a page with their schemas (here 2 – a bigger limit is refused naming the maximum), a cursor
                    path == "/v1/models" -> {
                        val q = ex.requestURI.rawQuery ?: ""
                        val limit = Regex("limit=(\\d+)").find(q)?.groupValues?.get(1)?.toInt() ?: 2
                        val all = listOf(
                            """{"endpoint_id":"meshy/v7.1/image-to-3d","metadata":{"display_name":"Meshy 7.1 Image to 3D","category":"image-to-3d","status":"active"},"openapi":$MESHY_SCHEMA}""",
                            """{"endpoint_id":"tripo3d/h3.1/image-to-3d","metadata":{"display_name":"Tripo H3.1 Image to 3D","category":"image-to-3d","status":"active"},"openapi":$TRIPO_SCHEMA}""",
                            """{"endpoint_id":"fal-ai/hyper3d/rodin/v2","metadata":{"display_name":"Hyper3D Rodin v2","category":"image-to-3d","status":"active"},"openapi":$RODIN_SCHEMA}""",
                            """{"endpoint_id":"fal-ai/hunyuan-motion","metadata":{"display_name":"Motion"},"openapi":{"paths":{"/fal-ai/hunyuan-motion":{"post":{"requestBody":{"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/MotionInput"}}}}}}},"components":{"schemas":{"MotionInput":{"properties":{"image_url":{"type":"string"}}},"MotionOutput":{"properties":{"fbx_file":{"type":"object"}}}}}}}""",
                            """{"endpoint_id":"fal-ai/broken","metadata":{"display_name":"no schema"},"openapi":{"error":{"code":"x","message":"y"}}}""",
                        )
                        if (limit > 2) reply(ex, 400, """{"error":{"type":"validation_error","message":"Requested limit $limit exceeds maximum of 2 for this query"}}""")
                        else {
                            val page = Regex("cursor=(\\d+)").find(q)?.groupValues?.get(1)?.toInt() ?: 0
                            val items = all.drop(page * limit).take(limit)
                            val more = (page + 1) * limit < all.size
                            reply(ex, 200, """{"models":[${items.joinToString(",")}],"next_cursor":${if (more) "\"${page + 1}\"" else "null"},"has_more":$more}""")
                        }
                    }
                    path == "/storage/upload/initiate" -> reply(ex, 200, """{"upload_url":"$base/upload/1","file_url":"$base/files/photo-${requests.size}.png"}""")
                    path.startsWith("/upload/") -> reply(ex, 200, "{}")
                    path == "/tripo3d/h3.1/image-to-3d" || path == "/fal-ai/hyper3d/rodin/v2" -> {
                        bodies[path] = String(body)
                        val id = "r${requests.size}"
                        reply(ex, 200, """{"request_id":"$id","status_url":"$base/q/$id/status","response_url":"$base/q/$id","cancel_url":"$base/q/$id/cancel"}""")
                    }
                    path.endsWith("/status") -> {
                        val n = polls.incrementAndGet()
                        reply(ex, 202, when {
                            n == 1 -> """{"status":"IN_QUEUE","queue_position":2}"""
                            n == 2 -> """{"status":"IN_PROGRESS","logs":[{"message":"Generating mesh…"}]}"""
                            else -> """{"status":"COMPLETED"}"""
                        })
                    }
                    path.endsWith("/cancel") -> reply(ex, 202, """{"status":"CANCELLATION_REQUESTED"}""")
                    path.startsWith("/q/") -> if (fail) reply(ex, 422, """{"detail":[{"msg":"image could not be processed"}]}""")
                        else reply(ex, 200, """{"model_mesh":{"url":"$base/out/model.glb","content_type":"model/gltf-binary","file_name":"model.glb"},"rendered_image":{"url":"$base/out/preview.webp"}}""")
                    path == "/out/model.glb" -> {
                        val glb = ModelAssetsTests.glb(ModelAssetsTests.TRIANGLE.replace("[1,1,0]", "[7,7,0]"))
                        ex.sendResponseHeaders(200, glb.size.toLong())
                        ex.responseBody.use { it.write(glb) }
                    }
                    else -> reply(ex, 404, """{"detail":"not found $path"}""")
                }
            }
            server.start()
        }

        @JvmStatic
        @AfterAll
        fun stop() = server.stop(0)

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            registry.add("cabicad.data-dir") { dir.toString() }
            registry.add("cabicad.models.fal.api-url") { base }
            registry.add("cabicad.models.fal.queue-url") { base }
            registry.add("cabicad.models.fal.rest-url") { base }
            registry.add("cabicad.models.fal.poll-ms") { "100" }
        }
    }

    private fun json(s: String) = mapper.readTree(s)

    @Test
    fun `capabilities from the schema and the input of an order`() {
        val tripo = FalCatalog.capabilities(json(TRIPO_SCHEMA))
        assertEquals("image_url", tripo.imageField)
        assertEquals("no", tripo.textWithImages)
        val rodin = FalCatalog.capabilities(json(RODIN_SCHEMA))
        assertEquals("yes", rodin.textWithImages)
        assertEquals(5, rodin.images)
        val meshy = FalCatalog.capabilities(json(MESHY_SCHEMA))
        assertEquals("texture", meshy.textWithImages)
        val order = ModelOrder(prompt = "black fridge", texturePrompt = "matte black", images = listOf("u1" to "front", "u2" to "back"), faceLimit = 30000, quality = "standard", size = listOf(600.0, 1860.0, 650.0))
        assertEquals(mapOf("image_url" to "u1", "face_limit" to 30000, "texture" to true, "pbr" to true, "texture_quality" to "standard", "geometry_quality" to "standard"), FalCatalog.input(tripo, order))
        val r = FalCatalog.input(rodin, order)
        assertEquals("black fridge", r["prompt"])
        assertEquals(listOf("u1", "u2"), r["input_image_urls"])
        assertEquals("150K Triangle", r["quality_mesh_option"])
        assertEquals("PBR", r["material"])
        assertEquals(listOf(600, 1860, 650), r["bbox_condition"])
        val m = FalCatalog.input(meshy, order)
        assertEquals("matte black", m["texture_prompt"])
        assertNull(m["prompt"])
        assertEquals(30000, m["target_polycount"])
        // the GLB in the results of different models
        assertEquals("a.glb", FalCatalog.glbUrl(json("""{"model_mesh":{"url":"a.glb","content_type":"model/gltf-binary"}}""")))
        assertEquals("b.glb", FalCatalog.glbUrl(json("""{"model_urls":{"glb":{"url":"b.glb"},"obj":{"url":"b.obj"}}}""")))
        assertEquals("c.glb?x=1", FalCatalog.glbUrl(json("""{"output":{"files":[{"url":"c.obj"},{"url":"c.glb?x=1"}]}}""")))
        assertNull(FalCatalog.glbUrl(json("""{"images":[{"url":"x.png"}]}""")))
    }

    @Test
    fun `settings, the catalog, a generation through the queue and the limits of the price`() {
        // no key – 409 with the way to the settings
        mockMvc.post("/api/models/generate") { contentType = MediaType.APPLICATION_JSON; content = """{"mode":"text","prompt":"x"}""" }.andExpect { status { isConflict() } }
        mockMvc.put("/api/models/settings") { contentType = MediaType.APPLICATION_JSON; content = """{"key":"fal-test-key-0123456789abcdef","maxPerModel":0.35,"monthlyLimit":0.5}""" }.andExpect { status { isOk() } }
        val view = json(mockMvc.get("/api/models/settings").andReturn().response.contentAsString)
        assertTrue(view["configured"].asBoolean() && view["keyHint"].asText() == "fal-…cdef" && !view.has("key"))
        assertTrue(Files.readString(dir.resolve("models/fal-settings.json")).let { !it.contains("0123456789") })
        mockMvc.post("/api/models/settings/test").andExpect { status { isOk() } }
        // the catalog: models taking photos, with what they take; the one without a schema left out
        val list = json(mockMvc.get("/api/models/fal/models?mode=image").andReturn().response.contentAsString)
        assertEquals(listOf("meshy/v7.1/image-to-3d", "tripo3d/h3.1/image-to-3d", "fal-ai/hyper3d/rodin/v2"), list.map { it["endpointId"].asText() })
        assertEquals(listOf("texture", "no", "yes"), list.map { it["capabilities"]["textWithImages"].asText() })
        assertEquals(0.3, list[1]["estimate"].asDouble(), 1e-9) // a known price (fal bills Tripo in credits)
        assertEquals(1.2, list[0]["estimate"].asDouble(), 1e-9) // textured (as ordered) – the known price, not the base 0,80 of the price list
        assertTrue(list[1]["recommended"].asBoolean())
        assertTrue(requests.any { it.startsWith("GET /v1/models/pricing") && it.endsWith("Key fal-test-key-0123456789abcdef") })

        // a generation from a photo (Tripo – the default): uploaded, queued, polled, the GLB kept
        val photo = Base64.getEncoder().encodeToString(byteArrayOf(-119, 80, 78, 71, 1, 2, 3))
        val started = json(mockMvc.post("/api/models/generate") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"image","prompt":"czarna lodówka","images":[{"data":"$photo","mediaType":"image/png","view":"front"}],"faceLimit":30000,"size":{"width":600,"height":1860,"depth":650}}"""
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString)
        val id = started["id"].asText()
        assertEquals("queued", started["status"].asText())
        assertEquals(0.3, started["estimate"].asDouble(), 1e-9)
        val sent = json(bodies["/tripo3d/h3.1/image-to-3d"]!!)
        assertTrue(sent["image_url"].asText().startsWith("http://127.0.0.1") && !sent.has("prompt") && sent["face_limit"].asInt() == 30000, "the photo by its CDN URL, no description (Tripo takes none): $sent")
        var t = started
        for (i in 0 until 100) {
            t = json(mockMvc.get("/api/models/generate/$id").andReturn().response.contentAsString)
            if (t["status"].asText() !in setOf("queued", "running")) break
            Thread.sleep(100)
        }
        assertEquals("success", t["status"].asText(), t.toString())
        assertTrue(store.find(t["asset"].asText()) != null)
        assertTrue(t["preview"].asText().endsWith("preview.webp"))
        assertEquals(0.3, json(mockMvc.get("/api/models/settings").andReturn().response.contentAsString)["spentThisMonth"].asDouble(), 1e-9)

        // over the monthly limit (0.30 spent + 0.30 > 0.50) – 409 with the estimate; confirmed – it goes
        val cost = json(mockMvc.post("/api/models/generate") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"image","images":[{"data":"$photo","mediaType":"image/png"}]}"""
        }.andExpect { status { isConflict() } }.andReturn().response.contentAsString)
        assertEquals("cost-confirm", cost["code"].asText())
        assertTrue(cost["message"].asText().contains("limit"))
        // Rodin (0.40 > 0.35 a model): a description with the photos, the size as a condition
        mockMvc.put("/api/models/settings") { contentType = MediaType.APPLICATION_JSON; content = """{"imageModel":"fal-ai/hyper3d/rodin/v2","monthlyLimit":5}""" }
        mockMvc.post("/api/models/generate") { contentType = MediaType.APPLICATION_JSON; content = """{"mode":"image","prompt":"black fridge","images":[{"data":"$photo","mediaType":"image/png"}]}""" }.andExpect { status { isConflict() } }
        fail = true
        val rodin = json(mockMvc.post("/api/models/generate") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"mode":"image","prompt":"black fridge","images":[{"data":"$photo","mediaType":"image/png"}],"size":{"width":600,"height":1860,"depth":650},"confirmCost":true}"""
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString)
        val rb = json(bodies["/fal-ai/hyper3d/rodin/v2"]!!)
        assertEquals("black fridge", rb["prompt"].asText())
        assertEquals(listOf(600, 1860, 650), rb["bbox_condition"].map { it.asInt() })
        polls.set(5)
        for (i in 0 until 100) {
            t = json(mockMvc.get("/api/models/generate/${rodin["id"].asText()}").andReturn().response.contentAsString)
            if (t["status"].asText() !in setOf("queued", "running")) break
            Thread.sleep(100)
        }
        assertEquals("failed", t["status"].asText())
        assertTrue(t["message"].asText().contains("image could not be processed"), t["message"].asText())
        fail = false
        // the image editing needs the visualisations' settings (OpenRouter) – not set here
        mockMvc.post("/api/models/edit-image") { contentType = MediaType.APPLICATION_JSON; content = """{"image":{"data":"$photo","mediaType":"image/png"},"instruction":"czarna"}""" }.andExpect { status { isConflict() } }
        // from another computer – forbidden
        mockMvc.post("/api/models/generate") { contentType = MediaType.APPLICATION_JSON; content = "{}"; with { it.remoteAddr = "192.168.1.20"; it } }.andExpect { status { isForbidden() } }
    }
}
