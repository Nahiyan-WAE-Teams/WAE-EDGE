package com.wae.edge

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal data class HubModel(
    val id: String,
    val downloads: Long,
    val likes: Long,
    val pipeline: String?,
    val gated: Boolean,
    val lastModified: String?
)

internal data class HubFile(
    val path: String,
    val sizeBytes: Long?,
    val oid: String?,
    val lfsSha256: String?
) {
    val isGguf: Boolean get() = path.endsWith(".gguf", ignoreCase = true)
    val displayName: String get() = path.substringAfterLast('/')
}

internal class HuggingFaceRepository(
    private val tokenProvider: () -> String? = { null },
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000
) {
    fun searchModels(query: String, limit: Int = 30): List<HubModel> {
        val params = buildList {
            add("sort=downloads")
            add("direction=-1")
            add("limit=${limit.coerceIn(1, 100)}")
            if (query.isNotBlank()) add("search=${encode(query.trim())}")
        }.joinToString("&")
        val array = JSONArray(get("https://huggingface.co/api/models?$params"))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                val gatedValue = item.opt("gated")
                add(
                    HubModel(
                        id = id,
                        downloads = item.optLong("downloads", 0L),
                        likes = item.optLong("likes", 0L),
                        pipeline = item.optString("pipeline_tag").takeIf { it.isNotBlank() && it != "null" },
                        gated = gatedValue == JSONObject.NULL || gatedValue == true ||
                            (gatedValue is String && gatedValue != "false" && gatedValue.isNotBlank()),
                        lastModified = item.optString("lastModified").takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
    }

    fun listGgufFiles(modelId: String, revision: String = "main"): List<HubFile> {
        require(isValidModelId(modelId)) {
            "Invalid Hugging Face model ID."
        }
        val encodedRevision = encode(revision)
        val endpoint = "https://huggingface.co/api/models/${modelId}/tree/${encodedRevision}?recursive=true&expand=true"
        val array = JSONArray(get(endpoint))
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (item.optString("type") != "file") continue
                val path = item.optString("path").takeIf { it.isNotBlank() } ?: continue
                if (!path.endsWith(".gguf", ignoreCase = true)) continue
                val lfs = item.optJSONObject("lfs")
                add(
                    HubFile(
                        path = path,
                        sizeBytes = item.optLong("size", -1L).takeIf { it >= 0L },
                        oid = item.optString("oid").takeIf { it.isNotBlank() && it != "null" },
                        lfsSha256 = lfs?.optString("sha256")?.takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
    }

    fun downloadUrl(modelId: String, path: String, revision: String = "main"): String {
        require(modelId.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
            "Invalid Hugging Face model ID."
        }
        val encodedPath = path.split('/').joinToString("/") { encode(it) }
        return "https://huggingface.co/$modelId/resolve/${encode(revision)}/$encodedPath"
    }

    private fun get(address: String): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "WAE-edge-Android/0.1")
        tokenProvider()?.takeIf { it.isNotBlank() }?.let {
            connection.setRequestProperty("Authorization", "Bearer $it")
        }
        return try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            if (status !in 200..299) {
                val message = runCatching { JSONObject(body).optString("error") }.getOrNull()
                throw IllegalStateException(
                    when (status) {
                        401, 403 -> "This repository requires Hugging Face authentication or access approval."
                        404 -> "Repository or revision not found."
                        429 -> "Hugging Face rate limit reached. Try again shortly."
                        else -> message?.takeIf { it.isNotBlank() } ?: "Hugging Face returned HTTP $status."
                    }
                )
            }
            body
        } finally {
            connection.disconnect()
        }
    }

    private fun isValidModelId(value: String): Boolean {
        val parts = value.split('/')
        return parts.size == 2 && parts.all { part ->
            part != "." && part != ".." &&
                part.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*"))
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
