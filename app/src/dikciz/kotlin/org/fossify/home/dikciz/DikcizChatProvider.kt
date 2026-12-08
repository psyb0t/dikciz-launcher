package org.fossify.home.dikciz

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinking
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.collect
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject

@OptIn(kotlin.time.ExperimentalTime::class)
internal class DikcizChatProvider(private val profile: JSONObject) : AutoCloseable {
    private val isAnthropic = profile.getString("protocol") == "anthropic"
    private val transport = HttpClient(OkHttp) {
        followRedirects = false
        engine { config { followRedirects(false); followSslRedirects(false) } }
    }
    private val anthropicStream = DikcizChatAnthropicStream()
    private val factory = KtorKoogHttpClient.Factory(transport).let { if (isAnthropic) anthropicStream.factory(it) else it }
    private val baseURL = profile.getString("baseUrl").trimEnd('/').removeSuffix("/v1")
    private val timeout = ConnectionTimeoutConfig(
        requestTimeoutMillis = profile.getLong("timeoutMilliseconds"),
        connectTimeoutMillis = minOf(profile.getLong("timeoutMilliseconds"), CONNECTION_TIMEOUT_MILLISECONDS),
        socketTimeoutMillis = profile.getLong("timeoutMilliseconds"),
    )
    private val model = LLModel(
        provider = if (isAnthropic) LLMProvider.Anthropic else LLMProvider.OpenAI,
        id = profile.getString("model").ifBlank { "discovery" },
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools, LLMCapability.Temperature,
            LLMCapability.OpenAIEndpoint.Completions, LLMCapability.Thinking) +
            listOfNotNull(LLMCapability.Vision.Image.takeIf { profile.optBoolean(DikcizChatSettings.VISION) }),
        contextLength = profile.getLong("contextTokens"),
        maxOutputTokens = profile.getLong("maxOutputTokens"),
    )
    private val client: LLMClient = if (isAnthropic) {
        AnthropicLLMClient(profile.optString("apiKey"),
            AnthropicClientSettings(baseUrl = baseURL, modelVersionsMap = mapOf(model to model.id), timeoutConfig = timeout), factory)
    } else {
        OpenAILLMClient(profile.optString("apiKey"), OpenAIClientSettings(baseUrl = baseURL, timeoutConfig = timeout), factory)
    }

    suspend fun models(): JSONArray = withTimeout(profile.getLong("timeoutMilliseconds")) {
        val headers = if (isAnthropic) mapOf(
            "x-api-key" to profile.optString("apiKey"),
            "anthropic-version" to AnthropicClientSettings().apiVersion,
        ) else mapOf("Authorization" to "Bearer ${profile.optString("apiKey")}")
        val discovery = factory.create(
            clientName = "dikciz-model-discovery",
            baseUrl = baseURL,
            headers = headers,
            queryParameters = emptyMap(),
            requestTimeoutMillis = timeout.requestTimeoutMillis,
            connectTimeoutMillis = timeout.connectTimeoutMillis,
            socketTimeoutMillis = timeout.socketTimeoutMillis,
            json = Json { ignoreUnknownKeys = true },
        )
        val models = linkedMapOf<String, JSONObject>()
        val cursors = mutableSetOf<String>()
        var parameters = emptyMap<String, String>()
        try {
            repeat(MAXIMUM_MODEL_PAGES) {
                val page = JSONObject(discovery.get("v1/models", JsonObject::class, parameters).toString())
                val data = page.getJSONArray("data")
                require(data.length() <= MAXIMUM_MODELS) { "Model page is too large" }
                for (index in 0 until data.length()) {
                    val model = DikcizChatModelLimits.providerModel(data.getJSONObject(index))
                    models[model.getString("id")] = model
                }
                require(models.size <= MAXIMUM_MODELS) { "Too many provider models" }
                if (!page.optBoolean("has_more", false)) return@withTimeout JSONArray(models.values.toList())
                val cursor = page.optString("last_id").ifBlank { data.optJSONObject(data.length() - 1)?.optString("id").orEmpty() }
                require(cursor.isNotBlank() && cursor.length <= 2048 && cursors.add(cursor)) { "Invalid model page cursor" }
                parameters = mapOf((if (isAnthropic) "after_id" else "after") to cursor)
            }
            error("Too many model pages")
        } finally {
            discovery.close()
        }
    }

    suspend fun stream(
        messages: List<Message>,
        onBlock: (String, Int?, String, Boolean) -> Unit,
        withTools: Boolean = true,
        maximumOutput: Int = profile.getInt("maxOutputTokens"),
        tools: List<ToolDescriptor> = TOOLS,
    ): Message.Assistant {
        anthropicStream.reset()
        val parts = linkedMapOf<Pair<String, Int?>, MessagePart.ResponsePart>()
        val partialText = linkedMapOf<Int?, StringBuilder>()
        var metadata = ResponseMetaInfo.Empty
        var finishReason: String? = null
        var ended = false
        val offeredTools = if (withTools) tools else emptyList()
        val normalized = DikcizChatToolArguments.forProvider(if (profile.optBoolean(DikcizChatSettings.VISION)) messages else textOnly(messages)).let {
            if (isAnthropic) groupAnthropicToolResults(it) else it
        }
        val boundRequest = if (isAnthropic && model.id in DikcizChatAnthropicPrefix.MODELS) {
            DikcizChatAnthropicPrefix.prepare(normalized, offeredTools)
        } else null
        val requestMessages = if (isAnthropic) boundRequest?.messages ?: normalized else openAIImages(normalized)
        client.executeStreaming(
            Prompt(requestMessages, "dikciz-chat", parameters(maximumOutput)),
            model,
            offeredTools,
        ).collect { frame ->
            when (frame) {
                is StreamFrame.TextDelta -> {
                    partialText.getOrPut(frame.index) { StringBuilder() }.append(frame.text)
                    onBlock("text", frame.index, frame.text, false)
                }
                is StreamFrame.TextComplete -> {
                    parts["text" to frame.index] = MessagePart.Text(frame.text)
                    onBlock("text", frame.index, frame.text, true)
                }
                is StreamFrame.ReasoningDelta -> onBlock("reasoning", frame.index, frame.text ?: frame.summary.orEmpty(), false)
                is StreamFrame.ReasoningComplete -> {
                    val reasoning = MessagePart.Reasoning(frame.content, frame.summary, frame.encrypted, frame.id)
                    parts["reasoning" to frame.index] = if (isAnthropic) anthropicStream.reasoning(frame.index, reasoning) else reasoning
                    onBlock("reasoning", frame.index, frame.content.joinToString("\n"), true)
                }
                is StreamFrame.ToolCallDelta -> if (withTools) onBlock("tool", frame.index, frame.content.orEmpty(), false)
                is StreamFrame.ToolCallComplete -> if (withTools) {
                    val arguments = DikcizChatToolArguments.incoming(frame.content)
                    parts["tool" to frame.index] = MessagePart.Tool.Call(frame.id, frame.name, arguments)
                    onBlock("tool", frame.index, JSONObject().put("id", frame.id).put("name", frame.name).put("arguments", arguments).toString(), true)
                }
                is StreamFrame.End -> {
                    ended = true
                    metadata = frame.metaInfo
                    finishReason = frame.finishReason
                }
            }
        }
        check(ended && !finishReason.isNullOrBlank()) { "Provider stream ended without a completion reason" }
        check(!isAnthropic || anthropicStream.completed) { "Anthropic stream ended without message_stop" }
        if (isAnthropic) {
            anthropicStream.completeReasoning(requireSignature = !truncated(finishReason)).forEach { (index, reasoning) ->
                parts["reasoning" to index] = reasoning
                val text = reasoning.content.joinToString("\n").ifBlank { "Thinking text was not returned by the provider." }
                onBlock("reasoning", index, text, true)
            }
        }
        partialText.forEach { (index, text) -> parts.putIfAbsent("text" to index, MessagePart.Text(text.toString())) }
        check(parts.isNotEmpty() || truncated(finishReason)) { "Provider returned no text or tool calls" }
        metadata = metadata.copy(modelId = model.id, metadata = buildJsonObject {
            metadata.metadata?.forEach { (name, value) -> put(name, value) }
            put("dikcizProviderIdentity", identity(profile))
            boundRequest?.let { put(DikcizChatAnthropicPrefix.METADATA_KEY, it.prefix) }
        })
        val ordered = if (isAnthropic) parts.entries.sortedBy { it.key.second ?: Int.MAX_VALUE }.map { it.value } else parts.values.toList()
        return Message.Assistant(ordered, metadata, finishReason)
    }

    private fun parameters(maximumOutput: Int): LLMParams {
        if (isAnthropic) {
            val thinking = profile.optInt("thinkingTokens", 0)
            val effort = profile.optString("reasoning", "auto")
            if (model.id == SONNET_ADAPTIVE_MODEL) {
                val betweenTools = effort == "none"
                return AnthropicParams(maxTokens = maximumOutput, additionalProperties = buildMap {
                    put("thinking", buildJsonObject { put("type", if (betweenTools) "between_tools" else "adaptive") })
                    if (effort != "auto") put("output_config", buildJsonObject { put("effort", if (betweenTools) "low" else effort) })
                })
            }
            return AnthropicParams(maxTokens = maximumOutput,
                thinking = if (thinking > 0) AnthropicThinking.Enabled(thinking) else if (effort == "none") AnthropicThinking.Disabled() else null,
                additionalProperties = if (effort !in setOf("auto", "none")) mapOf(
                    "thinking" to buildJsonObject { put("type", "adaptive") },
                    "output_config" to buildJsonObject { put("effort", effort) },
                ) else null)
        }
        val reasoning = profile.optString("reasoning", "auto")
        val additional = buildMap {
            if (profile.optString("outputTokenField", "max_completion_tokens") == "max_tokens") put("max_tokens", JsonPrimitive(maximumOutput))
            if (reasoning != "auto") put("reasoning_effort", JsonPrimitive(reasoning))
        }
        return OpenAIChatParams(
            maxTokens = if (additional.containsKey("max_tokens")) null else maximumOutput,
            additionalProperties = additional,
        )
    }

    private fun groupAnthropicToolResults(messages: List<Message>): List<Message> = buildList {
        val pending = mutableListOf<MessagePart.RequestPart>()
        fun flush() {
            if (pending.isEmpty()) return
            add(Message.User(pending.toList(), RequestMetaInfo.Empty))
            pending.clear()
        }
        // Claude requires every result from one assistant batch in the next user message.
        for (message in messages) {
            if (message is Message.User && message.parts.isNotEmpty() && message.parts.all { it is MessagePart.Tool.Result }) {
                pending.addAll(message.parts)
            } else {
                flush()
                add(message)
            }
        }
        flush()
    }

    private fun textOnly(messages: List<Message>): List<Message> = messages.map { message ->
        if (message !is Message.User) return@map message
        val omitted = MessagePart.Text("[Image omitted for this text-only model.]")
        message.copy(parts = message.parts.map { part ->
            when (part) {
                is MessagePart.Attachment -> omitted
                is MessagePart.Tool.Result -> part.copy(parts = part.parts.map { if (it is MessagePart.Attachment) omitted else it })
                else -> part
            }
        })
    }

    private fun openAIImages(messages: List<Message>): List<Message> {
        val result = mutableListOf<Message>()
        val images = mutableListOf<MessagePart.RequestPart>()
        fun flushImages() {
            if (images.isEmpty()) return
            result.add(Message.User(images.toList(), RequestMetaInfo.Empty))
            images.clear()
        }
        for (message in messages) {
            if (message !is Message.User || message.parts.none { it is MessagePart.Tool.Result }) {
                flushImages()
                result.add(message)
                continue
            }
            val parts = message.parts.map { part ->
                if (part !is MessagePart.Tool.Result) return@map part
                images.addAll(part.parts.filterIsInstance<MessagePart.Attachment>())
                part.copy(parts = part.parts.filterNot { it is MessagePart.Attachment })
            }
            result.add(message.copy(parts = parts))
        }
        flushImages()
        return result
    }

    override fun close() { client.close(); transport.close() }

    companion object {
        private const val MAXIMUM_MODEL_PAGES = 20
        private const val MAXIMUM_MODELS = 2000
        private const val CONNECTION_TIMEOUT_MILLISECONDS = 60000L
        private const val SONNET_ADAPTIVE_MODEL = "claude-sonnet-5-5"
        val JSON = Json { ignoreUnknownKeys = true }
        fun truncated(reason: String?): Boolean = reason == "length" || reason == "max_tokens" || reason == "model_context_window_exceeded"
        fun identity(profile: JSONObject): String = profile.getString("protocol") + ":" + profile.getString("baseUrl").trimEnd('/') + ":" + profile.getString("model")
        fun encode(message: Message): String = JSON.encodeToString(Message.serializer(), message)
        fun decode(document: String): Message = JSON.decodeFromString(Message.serializer(), document)
        private fun parameter(name: String, description: String) = ToolParameterDescriptor(name, description, ToolParameterType.String)
        const val TOOL_SKILL = "phone_skill"
        const val TOOL_LIBRARY = "phone_library"
        const val TOOL_CHAT_VISIBILITY = "phone_chat_visibility"
        val TOOLS = listOf(
            ToolDescriptor(TOOL_CHAT_VISIBILITY, "Hide the chat before inspecting or interacting with the screen. Show this conversation again after verifying the result so the owner can read your reply.",
                requiredParameters = listOf(parameter("action", "hide or show"))),
            ToolDescriptor("phone_tools", "Search the phone MCP tool catalogue and return input schemas. Discovery never executes an action. Search a task, exact identifier or keywords. Ranked results support aliases, prefixes and typo correction. Use phone_call to execute a discovered tool. Follow hasMore with nextOffset to see more tools.",
                requiredParameters = listOf(parameter("query", "Ranked task or identifier search; empty lists the first page.")),
                optionalParameters = listOf(parameter("offset", "Decimal offset for the next page, initially 0."))),
            ToolDescriptor("phone_search", "Search offline phone documentation, recipes or current tool schemas. Returns ranked excerpts, exact IDs and URIs. No model or network required. Read a returned URI with phone_resource, or use dikciz_search_read through phone_call for the full document. Search a concise task; do not enumerate the entire resource catalog.",
                requiredParameters = listOf(parameter("query", "Plain text task, keywords or identifier, at most 16 terms.")),
                optionalParameters = listOf(parameter("collection", "docs by default, tools for exact installed contracts, or an owner collection."), parameter("limit", "Decimal string from 1 to 20; defaults to 5."), parameter("offset", "Decimal string from 0 to 10000; defaults to 0."))),
            ToolDescriptor("phone_call", "Call an exact tool from current phone_tools or phone_search discovery. Supply its required native parameters with their advertised types inside the arguments_json string. Returns its real result, errors, permission recovery and a live toolContract when rejected. Never assume acceptance means completion.",
                requiredParameters = listOf(parameter("name", "Exact discovered MCP tool name."), parameter("arguments_json", "String containing a strict JSON object matching the discovered inputSchema, including every required field. Use the string {} when the native tool takes no arguments."))),
            ToolDescriptor(TOOL_SKILL, "Load an enabled skill by exact name from the current skill catalog. Returns its instructions, directory and revision. Supporting files are read separately with phone_library.",
                requiredParameters = listOf(parameter("name", "Exact skill name, such as dikciz-write-app."))),
            ToolDescriptor(TOOL_LIBRARY, "List skills, agents and rules, or read one relative library file such as a skill reference. Loading files does not execute code.",
                requiredParameters = listOf(parameter("action", "list or read")), optionalParameters = listOf(parameter("path", "Relative path returned by list; required for read."))),
            ToolDescriptor("phone_agent", "Delegate a task to an installed named agent. It runs with an isolated persistent conversation and returns its final answer and conversationId. Inherits this turn's read-only mode and tool restrictions; agent files can narrow access. Calls share parent cancellation, timeout and a two-level delegation limit. Discover names with phone_library.",
                requiredParameters = listOf(parameter("name", "Exact installed agent name."), parameter("prompt", "Self-contained task, at most 32768 characters. Supply necessary context, without credentials."))),
            ToolDescriptor("phone_resources", "List the phone's short MCP documentation resources and recipes.", optionalParameters = listOf(parameter("cursor", "Opaque nextCursor from the previous resource page."))),
            ToolDescriptor("phone_resource", "Read documentation using an exact URI returned by phone_search or phone_resources. Do not invent URIs or use tool names as URIs. Resource errors are tool results; correct the URI and continue.", requiredParameters = listOf(parameter("uri", "Exact URI from phone_search or phone_resources."))),
        )
    }
}
