package com.wae.edge

import android.content.Context
import android.net.Uri
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stores the user's imported model references locally.
 *
 * The document itself stays in the provider selected by the user. Only its
 * display metadata and content URI are stored in app preferences.
 */
internal class ModelLibraryStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences(
        "wae_edge_model_library",
        Context.MODE_PRIVATE
    )

    fun load(): List<ModelEntry> {
        val raw = preferences.getString(KEY_MODELS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            val grants = appContext.contentResolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()

            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val uri = item.optString("uri").takeIf { it.isNotBlank() } ?: continue
                    add(
                        ModelEntry(
                            name = item.optString("name", "Imported GGUF model"),
                            format = item.optString("format", "GGUF · imported file"),
                            uri = uri,
                            sizeBytes = item.optLong("sizeBytes", -1L).takeIf { it >= 0L },
                            accessible = if (uri.startsWith("content://")) uri in grants else File(uri).isFile
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isAccessible(source: String?): Boolean {
        if (source.isNullOrBlank()) return false
        if (!source.startsWith("content://")) return File(source).isFile
        val uri = Uri.parse(source)
        val hasGrant = appContext.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
        if (!hasGrant) return false
        return runCatching {
            appContext.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    fun save(models: List<ModelEntry>) {
        val array = JSONArray()
        models.forEach { model ->
            val uri = model.uri ?: return@forEach
            array.put(
                JSONObject()
                    .put("name", model.name)
                    .put("format", model.format)
                    .put("uri", uri)
                    .put("sizeBytes", model.sizeBytes ?: JSONObject.NULL)
            )
        }
        preferences.edit().putString(KEY_MODELS, array.toString()).apply()
    }

    companion object {
        private const val KEY_MODELS = "imported_models_v1"
    }
}
