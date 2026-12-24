package gallerybridge.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The stateless subset of the Model Context Protocol that a tools-only server needs. */
class McpServer(private val tools: List<Tool>, private val version: String) {

    /** Answers one JSON-RPC message. Returns null for notifications, which get no reply. */
    fun handle(message: String): String? {
        val request = try {
            Json.parseToJsonElement(message) as? JsonObject
        } catch (e: SerializationException) {
            return error(JsonNull, -32700, "Parse error")
        } ?: return error(JsonNull, -32600, "Expected a single JSON-RPC request")

        val method = (request["method"] as? JsonPrimitive)?.contentOrNull
        val id = request["id"] ?: return null
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "initialize" -> reply(id, initialize(params))
            "ping" -> reply(id, JsonObject(emptyMap()))
            "tools/list" -> reply(id, toolList())
            "tools/call" -> call(id, params)
            else -> error(id, -32601, "Method not found: $method")
        }
    }

    private fun initialize(params: JsonObject) = buildJsonObject {
        val wanted = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        put("protocolVersion", if (wanted in PROTOCOLS) wanted else PROTOCOLS.first())
        putJsonObject("capabilities") { putJsonObject("tools") {} }
        putJsonObject("serverInfo") {
            put("name", "gallery-bridge")
            put("title", "Gallery Bridge")
            put("version", version)
        }
        put(
            "instructions",
            "Organises the photo gallery on the owner's Android phone. Look first (gallery_summary, search_photos), " +
                "then use propose_plan. Plans take effect only when the owner approves them in the app.",
        )
    }

    private fun toolList() = buildJsonObject {
        putJsonArray("tools") {
            tools.forEach { tool ->
                addJsonObject {
                    put("name", tool.name)
                    put("title", tool.title)
                    put("description", tool.description)
                    put("inputSchema", tool.inputSchema)
                    putJsonObject("annotations") {
                        put("title", tool.title)
                        put("readOnlyHint", tool.readOnly)
                        put("destructiveHint", false)
                        put("openWorldHint", false)
                    }
                }
            }
        }
    }

    private fun call(id: JsonElement, params: JsonObject): String {
        val name = (params["name"] as? JsonPrimitive)?.contentOrNull
        val tool = tools.find { it.name == name } ?: return error(id, -32602, "Unknown tool: $name")
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val (content, failed) = try {
            tool.run(arguments) to false
        } catch (e: ToolException) {
            listOf(Content.Text(e.message.orEmpty())) to true
        } catch (e: Exception) {
            listOf(Content.Text("The app hit an unexpected problem (${e.javaClass.simpleName}).")) to true
        }
        return reply(id, buildJsonObject {
            putJsonArray("content") {
                content.forEach {
                    addJsonObject {
                        when (it) {
                            is Content.Text -> {
                                put("type", "text")
                                put("text", it.text)
                            }
                            is Content.Jpeg -> {
                                put("type", "image")
                                put("data", it.base64)
                                put("mimeType", "image/jpeg")
                            }
                        }
                    }
                }
            }
            put("isError", failed)
        })
    }

    private fun reply(id: JsonElement, result: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }.toString()

    private fun error(id: JsonElement, code: Int, message: String) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("error") {
            put("code", code)
            put("message", message)
        }
    }.toString()

    private companion object {
        val PROTOCOLS = listOf("2025-11-25", "2025-06-18", "2025-03-26")
    }
}
