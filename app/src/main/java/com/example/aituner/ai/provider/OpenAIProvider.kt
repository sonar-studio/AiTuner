package com.example.aituner.ai.provider

import com.example.aituner.AiTunerApp
import com.example.aituner.ai.AiConfig
import com.example.aituner.ai.AiMessage
import com.example.aituner.ai.AiProvider
import com.example.aituner.ai.AiProviderId
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * OpenAI-compatible provider with SSE streaming support.
 */
class OpenAIProvider(
    private val config: AiConfig,
    private val gson: Gson = Gson()
) : AiProvider {

    override val name = "OpenAI-compatible"
    override val providerId = AiProviderId.OPENAI

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private val JSON = "application/json; charset=utf-8".toMediaType()

    @Suppress("UNCHECKED_CAST")
    override suspend fun chat(messages: List<AiMessage>): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val body = buildRequestBody(messages, stream = false)
                val request = buildRequest(body)
                val call = client.newCall(request)
                val job = coroutineContext[Job]
                if (job != null) job.invokeOnCompletion { call.cancel() }

                val response = call.execute()
                response.use {
                    val responseBody = it.body?.string() ?: ""
                    val httpCode = it.code
                    AiTunerApp.logDebug("OpenAI", "Response code: $httpCode")

                    val root = try {
                        gson.fromJson<Map<String, Any?>>(
                            responseBody,
                            object : TypeToken<Map<String, Any?>>() {}.type
                        )
                    } catch (e: JsonSyntaxException) {
                        if (!it.isSuccessful) return@withContext Result.failure(IOException("Server error $httpCode"))
                        return@withContext Result.success(responseBody.take(256))
                    }

                    val content = extractContent(root ?: emptyMap())
                    if (!it.isSuccessful || content == null) {
                        val error = (root?.get("error") as? Map<*, *>)?.get("message") as? String
                        return@withContext Result.failure(IOException(error ?: "Server error $httpCode"))
                    }
                    Result.success(content.trim())
                }
            } catch (e: IOException) {
                Result.failure(e)
            } catch (e: Exception) {
                Result.failure(IOException("Error: ${e.message}", e))
            }
        }

    override fun chatStream(messages: List<AiMessage>): Flow<String> = flow {
        withContext(Dispatchers.IO) {
            val request = buildRequest(buildRequestBody(messages, stream = true))
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException(response.body?.string() ?: "HTTP ${response.code}")
                }

                val input = response.body?.byteStream() ?: throw IOException("Empty response body")
                BufferedReader(InputStreamReader(input)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        try {
                            val root = gson.fromJson<Map<String, Any?>>(
                                data,
                                object : TypeToken<Map<String, Any?>>() {}.type
                            )
                            val choices = root?.get("choices") as? List<*>
                            val first = choices?.firstOrNull() as? Map<*, *>
                            val delta = first?.get("delta") as? Map<*, *>
                            val content = delta?.get("content") as? String
                            if (!content.isNullOrEmpty()) emit(content)
                        } catch (_: Exception) {
                            // Ignore malformed SSE frames.
                        }
                    }
                }
            }
        }
    }

    private fun buildRequestBody(messages: List<AiMessage>, stream: Boolean): String {
        val map = mapOf(
            "model" to config.model,
            "messages" to messages.map { msg ->
                mapOf(
                    "role" to when (msg.role) {
                        AiMessage.Role.SYSTEM -> "system"
                        AiMessage.Role.USER -> "user"
                        AiMessage.Role.ASSISTANT -> "assistant"
                    },
                    "content" to msg.content
                )
            },
            "temperature" to 0.7,
            "max_tokens" to 2048,
            "stream" to stream
        )
        return gson.toJson(map)
    }

    /**
     * Accepts either a host/base URL or a complete OpenAI-compatible API base:
     * - https://api.openai.com
     * - https://api.openai.com/v1
     * - https://generativelanguage.googleapis.com/v1beta/openai
     * - https://example.com/v1/chat/completions
     */
    private fun endpointUrl(): String {
        val base = config.baseUrl.trim().trimEnd('/')
        return when {
            base.endsWith("/chat/completions") -> base
            base.endsWith("/v1") -> "$base/chat/completions"
            base.endsWith("/openai") -> "$base/chat/completions"
            else -> "$base/v1/chat/completions"
        }
    }

    private fun buildRequest(body: String): Request {
        val builder = Request.Builder()
            .url(endpointUrl())
            .post(body.toRequestBody(JSON))
            .addHeader("Content-Type", "application/json")
        if (config.apiKey.isNotEmpty()) {
            builder.addHeader("Authorization", "Bearer ${config.apiKey}")
        }
        return builder.build()
    }

    private fun extractContent(root: Map<String, Any?>): String? {
        val choices = root["choices"] as? List<*>
        if (choices != null && choices.isNotEmpty()) {
            val first = choices[0] as? Map<*, *>
            val message = first?.get("message") as? Map<*, *>
            val text = message?.get("text") ?: message?.get("content")
            return text?.toString()
        }
        return root["content"] as? String
    }
}
