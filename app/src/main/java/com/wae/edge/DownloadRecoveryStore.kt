package com.wae.edge

import android.content.Context
import org.json.JSONObject

internal data class PendingModelDownload(
    val repoId: String,
    val path: String,
    val fileName: String,
    val sha256: String?
)

internal class DownloadRecoveryStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "wae_edge_download_recovery",
        Context.MODE_PRIVATE
    )

    fun load(): PendingModelDownload? {
        val raw = preferences.getString(KEY_PENDING, null) ?: return null
        return runCatching {
            val value = JSONObject(raw)
            PendingModelDownload(
                repoId = value.getString("repo"),
                path = value.getString("path"),
                fileName = value.getString("file"),
                sha256 = value.optString("sha256").takeIf { it.isNotBlank() && it != "null" }
            )
        }.getOrNull()
    }

    fun save(download: PendingModelDownload) {
        val value = JSONObject()
            .put("repo", download.repoId)
            .put("path", download.path)
            .put("file", download.fileName)
            .put("sha256", download.sha256)
        preferences.edit().putString(KEY_PENDING, value.toString()).apply()
    }

    fun clear() {
        preferences.edit().remove(KEY_PENDING).apply()
    }

    companion object {
        private const val KEY_PENDING = "pending_model_download_v1"
    }
}
