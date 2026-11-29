package com.wae.edge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class PendingModelDownload(
    val repoId: String,
    val path: String,
    val fileName: String,
    val sha256: String?,
    val sizeBytes: Long? = null
)

internal class DownloadRecoveryStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "wae_edge_download_recovery",
        Context.MODE_PRIVATE
    )

    fun load(): List<PendingModelDownload> {
        val raw = preferences.getString(KEY_PENDING, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optJSONObject(index) ?: continue
                    val repo = value.optString("repo")
                    val path = value.optString("path")
                    val file = value.optString("file")
                    if (repo.isBlank() || path.isBlank() || file.isBlank()) continue
                    add(
                        PendingModelDownload(
                            repoId = repo,
                            path = path,
                            fileName = file,
                            sha256 = value.optString("sha256").takeIf { it.isNotBlank() && it != "null" },
                            sizeBytes = value.optLong("sizeBytes", -1L).takeIf { it > 0L }
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(downloads: List<PendingModelDownload>) {
        val array = JSONArray()
        downloads.forEach { download ->
            array.put(
                JSONObject()
                    .put("repo", download.repoId)
                    .put("path", download.path)
                    .put("file", download.fileName)
                    .put("sha256", download.sha256)
                    .put("sizeBytes", download.sizeBytes)
            )
        }
        preferences.edit().putString(KEY_PENDING, array.toString()).apply()
    }

    companion object {
        private const val KEY_PENDING = "pending_model_download_queue_v1"
    }
}
