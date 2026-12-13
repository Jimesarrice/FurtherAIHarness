package dev.aiharness.agent

import dev.aiharness.agent.media.*
import kotlinx.serialization.json.*
import kotlin.test.*

class MediaProtocolTest {
    @Test fun `all five preset templates round trip and resolve JSON placeholders`() {
        val presets=MediaProtocol.presets()
        assertEquals(MediaProtocol.modes,presets.keys)
        presets.forEach{(mode,original)->
            val template=MediaTemplate.parse(original.json())
            val references=buildJsonArray{add(buildJsonObject{put("type","reference_image");put("url","https://example.com/ref.jpg")})}
            val body=MediaProtocol.body(mode,template,"包含 \"引号\" 与换行\n的提示",listOf("https://example.com/a.png"),references,buildJsonObject{put("duration",5)})
            assertEquals(template.model,body["model"]?.jsonPrimitive?.content)
            assertFalse(body.toString().contains("\"\$model\""))
            assertTrue(body["input"] is JsonObject)
            assertTrue(body["parameters"] is JsonObject)
        }
    }
    @Test fun `media references and image content remain arrays rather than escaped strings`() {
        val body=MediaProtocol.body("i2i",MediaProtocol.presets().getValue("i2i"),"修改",listOf("https://example.com/a.jpg"),JsonArray(emptyList()),buildJsonObject{})
        val content=body.getValue("input").jsonObject.getValue("messages").jsonArray.single().jsonObject.getValue("content").jsonArray
        assertEquals("https://example.com/a.jpg",content.first().jsonObject.getValue("image").jsonPrimitive.content)
        assertEquals("修改",content.last().jsonObject.getValue("text").jsonPrimitive.content)
    }
    @Test fun `custom body supports an unrelated provider schema without interpolating prompt syntax`() {
        val template=MediaTemplate.parse(buildJsonObject{
            put("model","other");put("submit_path","/v2/images");put("body",buildJsonObject{put("engine","\$model");put("description","\$prompt");put("options","\$parameters")})
            put("task_id_path","id");put("status_path","state");put("result_paths",buildJsonArray{add("assets.href")})
        })
        val body=MediaProtocol.body("t2i",template,"\$model must remain text",emptyList(),JsonArray(emptyList()),buildJsonObject{put("count",2)})
        assertEquals("\$model must remain text",body.getValue("description").jsonPrimitive.content)
        assertEquals(2,body.getValue("options").jsonObject.getValue("count").jsonPrimitive.int)
        val response=Json.parseToJsonElement("""{"assets":[{"href":"https://example.com/a"},{"href":"https://example.com/b"}]}""")
        assertEquals(2,MediaProtocol.values(response,template.resultPaths.single()).size)
    }
    @Test fun `service credentials cannot be redirected through template paths`() {
        listOf("http://host","https://user:secret@host","https://host/path","https://host?key=x").forEach{assertFailsWith<IllegalArgumentException>{MediaProtocol.origin(it)}}
        listOf("https://evil.example/x","//evil.example/x","/../x","/api\\evil").forEach{assertFails{MediaProtocol.path(it)}}
        assertEquals("https://example.com:443",MediaProtocol.origin("https://example.com:443/"))
    }
    @Test fun `full custom body can supply image fields according to actual provider schema`() {
        val custom=buildJsonObject{put("model","custom-video");put("start_image","https://example.com/a.jpg")}
        assertEquals(custom,MediaProtocol.body("i2v",MediaProtocol.presets().getValue("i2v"),"animate",emptyList(),JsonArray(emptyList()),buildJsonObject{},custom))
    }
    @Test fun `reference modes require their input before any submission`() {
        assertFails{MediaProtocol.body("i2v",MediaProtocol.presets().getValue("i2v"),"move",emptyList(),JsonArray(emptyList()),buildJsonObject{})}
        assertFails{MediaProtocol.body("r2v",MediaProtocol.presets().getValue("r2v"),"move",emptyList(),JsonArray(emptyList()),buildJsonObject{})}
    }
}
