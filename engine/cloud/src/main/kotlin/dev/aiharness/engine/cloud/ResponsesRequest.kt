package dev.aiharness.engine.cloud

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Responses has flat tools, and function calls/results are first-class input items. */
internal fun ChatCompletionRequest.toResponsesJson(
    includeSampling: Boolean,
    includeReasoning: Boolean = false,
    replay: ((List<JsonElement>, WireMessage) -> JsonArray?)? = null,
): JsonObject = buildJsonObject {
    put("model", model)
    put("stream", true)
    put("store", false)
    if (includeReasoning) put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
    max_tokens?.let { put("max_output_tokens", it) }
    if (includeSampling) {
        temperature?.let { put("temperature", it) }
        top_p?.let { put("top_p", it) }
    }
    reasoning_effort?.let { effort -> putJsonObject("reasoning") { put("effort", effort) } }
    put("input", JsonArray(buildList {
        for (m in messages) {
            if (!m.tool_calls.isNullOrEmpty()) {
                val original = replay?.invoke(this, m)
                if (original != null) {
                    addAll(original)
                    continue
                }
            }
            if (m.role == "tool") {
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", requireNotNull(m.tool_call_id))
                    put("output", responsesContent(m.content))
                })
                continue
            }
            if (m.tool_calls == null || (m.content as? JsonPrimitive)?.content != "") {
                add(buildJsonObject {
                    // Use an explicit discriminator even for plain-text history items.
                    put("type", "message")
                    put("role", m.role)
                    put("content", responsesContent(m.content, assistant = m.role == "assistant"))
                })
            }
            for (tool in m.tool_calls.orEmpty()) add(buildJsonObject {
                put("type", "function_call")
                put("call_id", tool.id)
                put("name", tool.function.name)
                put("arguments", tool.function.arguments)
            })
        }
    }))
    tools?.let { definitions -> put("tools", buildJsonArray {
        for (tool in definitions) add(buildJsonObject {
            put("type", "function")
            put("name", tool.function.name)
            put("description", tool.function.description)
            put("parameters", tool.function.parameters)
            put("strict", false)
        })
    }) }
}

private fun responsesContent(content: kotlinx.serialization.json.JsonElement, assistant: Boolean = false) =
    if (content !is JsonArray) content else buildJsonArray {
        for (part in content) {
            part as JsonObject
            add(buildJsonObject {
                if ((part["type"] as JsonPrimitive).content == "image_url") {
                    val image = part["image_url"] as JsonObject
                    put("type", "input_image")
                    put("image_url", image.getValue("url"))
                    put("detail", image.getValue("detail"))
                } else {
                    put("type", if (assistant) "output_text" else "input_text")
                    put("text", part.getValue("text"))
                }
            })
        }
    }
