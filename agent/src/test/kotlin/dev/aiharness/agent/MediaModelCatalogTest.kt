package dev.aiharness.agent

import dev.aiharness.agent.media.MediaModelCatalog
import dev.aiharness.agent.media.MediaProtocol
import dev.aiharness.agent.media.MediaProviderProfiles
import dev.aiharness.agent.media.MediaTemplate
import kotlinx.serialization.json.*
import kotlin.test.*

class MediaModelCatalogTest {
    @Test fun modelsKeepExactIdsAndUseOutputCapabilities() {
        val reply=Json.parseToJsonElement("""{"code":200,"data":{"object":"list","data":[
          {"id":"Doubao-Seedream-5.0-lite"},{"id":"MiniMax-H3"},{"id":"deepseek-v4-pro"},
          {"id":"provider/opaque-1","architecture":{"output_modalities":["video"]}},
          {"id":"provider/opaque-2","modes":["image_to_video"]},
          {"id":"MiniMax-M2.7","input_modalities":["image"],"output_modalities":["text"]}
        ]}}""").jsonObject
        val models=checkNotNull(MediaModelCatalog.parse(reply)).associateBy { it.id }
        assertEquals(setOf("t2i","i2i"),models.getValue("Doubao-Seedream-5.0-lite").modes)
        assertTrue("i2v" in models.getValue("MiniMax-H3").modes)
        assertTrue("i2v" in models.getValue("provider/opaque-1").modes)
        assertEquals(setOf("i2v"), models.getValue("provider/opaque-2").modes)
        assertTrue(models.getValue("deepseek-v4-pro").modes.isEmpty())
        assertTrue(models.getValue("MiniMax-M2.7").modes.isEmpty())
        assertNull(MediaModelCatalog.parse(Json.parseToJsonElement("""{"code":401,"data":null}""").jsonObject))
    }

    @Test fun explicitCatalogPathUsesTheSameAuthority() {
        val address=MediaModelCatalog.address("https://example.test:8443/api/v3/")
        assertEquals("https://example.test:8443",address.origin)
        assertEquals(listOf("/api/v3/models"),MediaModelCatalog.paths(address.origin,address.modelsPath))
        listOf("https:/api/v3", "https://user:pwd@example.test/v1", "https://example.test/../v1", "https://example.test/v1?secret=x")
            .forEach { assertFailsWith<IllegalArgumentException> { MediaModelCatalog.address(it) } }
    }

    @Test fun selectSeedreamAndH3WithNativeBodyAndCompatibleTaskQuery() {
        val service="https://aistore.hztele.com.cn"
        val templates=MediaProtocol.presets()
        val image=MediaProviderProfiles.select(service,"t2i",templates.getValue("t2i"),"Doubao-Seedream-5.0-lite")
        assertEquals("/v1/images/generations",image.submitPath)
        val imageBody=MediaProtocol.body("t2i",image,"猫咪",emptyList(),JsonArray(emptyList()),buildJsonObject { put("size","2848x1600") })
        assertEquals("Doubao-Seedream-5.0-lite",imageBody.getValue("model").jsonPrimitive.content)
        assertEquals("2848x1600",imageBody.getValue("size").jsonPrimitive.content)
        assertNull(imageBody["parameters"])
        val h3=MediaProviderProfiles.select(service,"i2v",templates.getValue("i2v"),"MiniMax-H3")
        assertEquals("/v1/video_generation",h3.submitPath)
        assertEquals("/v1/query/video_generation/{task_id}",h3.taskPath)
        assertTrue(h3.async); assertFalse(h3.dashScopeAsync)
        assertEquals(h3,MediaTemplate.parse(h3.json()))
        val firstFrame="data:image/png;base64,YQ=="
        val body=MediaProtocol.body("i2v",h3,"搓毛线球",listOf(firstFrame),JsonArray(emptyList()),MediaProviderProfiles.defaults("i2v",h3))
        assertEquals(5,body.getValue("duration").jsonPrimitive.int)
        val frame=body.getValue("content").jsonArray[1].jsonObject
        assertEquals("first_frame",frame.getValue("role").jsonPrimitive.content)
        assertEquals(firstFrame,frame.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> {
            MediaProtocol.body("i2v",h3,"搓毛线球",listOf(firstFrame),JsonArray(emptyList()),buildJsonObject { put("model","other") })
        }
    }
}
