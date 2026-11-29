package com.wae.edge

import android.content.Context
import android.net.Uri
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.GgufMetadataReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException

/**
 * App-facing adapter for the native llama.cpp engine.
 * SAF documents are copied once into app-private storage because the runtime
 * consumes a filesystem path and memory-maps GGUF files.
 */
internal class LocalInferenceController(context: Context) {
    private val appContext = context.applicationContext
    private val engine = AiChat.getInferenceEngine(appContext)
    private val preferences = appContext.getSharedPreferences("wae_edge_runtime", Context.MODE_PRIVATE)

    val state: StateFlow<InferenceEngine.State> get() = engine.state

    private var loadedModelUri: String? = preferences.getString("loaded_model_uri", null)

    suspend fun generate(
        model: ModelEntry,
        prompt: String,
        maxTokens: Int,
        onToken: (String) -> Unit
    ) {
        ensureLoaded(model)
        engine.sendUserPrompt(prompt, maxTokens.coerceIn(1, 4096)).collect(onToken)
    }

    private suspend fun ensureLoaded(model: ModelEntry) {
        val current = withTimeout(120_000L) {
            engine.state.first {
                it is InferenceEngine.State.Initialized ||
                    it is InferenceEngine.State.ModelReady ||
                    it is InferenceEngine.State.Error
            }
        }
        if (loadedModelUri == model.uri && current is InferenceEngine.State.ModelReady) return

        when (current) {
            is InferenceEngine.State.ModelReady,
            is InferenceEngine.State.Error -> engine.cleanUp()
            else -> Unit
        }

        val path = resolveModelPath(model)
        val modelFile = File(path)
        if (!GgufMetadataReader.create().ensureSourceFileFormat(modelFile)) {
            throw IOException("The selected file is not a valid GGUF model.")
        }

        engine.loadModel(path)
        engine.setSystemPrompt(
            "You are WAE edge, a helpful assistant running locally on the user's device. " +
                "Be accurate, concise, and transparent about uncertainty."
        )
        loadedModelUri = model.uri
        preferences.edit().putString("loaded_model_uri", model.uri).apply()
    }

    private suspend fun resolveModelPath(model: ModelEntry): String = withContext(Dispatchers.IO) {
        val source = model.uri ?: throw IOException("The selected model has no file reference.")
        if (!source.startsWith("content://")) {
            val file = File(source)
            if (!file.isFile || !file.canRead()) throw IOException("The model file is missing or unreadable.")
            return@withContext file.canonicalPath
        }

        val safeName = model.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
        val directory = File(appContext.filesDir, "models/imported").apply { mkdirs() }
        val target = File(directory, "import_${source.hashCode().toLong().let { kotlin.math.abs(it) }}_$safeName")
        if (target.isFile && (model.sizeBytes == null || target.length() == model.sizeBytes)) {
            return@withContext target.absolutePath
        }

        val requiredBytes = model.sizeBytes ?: 0L
        val reserveBytes = 128L * 1024L * 1024L
        if (requiredBytes > 0L && directory.usableSpace < requiredBytes + reserveBytes) {
            throw IOException("Not enough app storage to prepare this model. Free at least ${(requiredBytes + reserveBytes - directory.usableSpace).asGb()} more.")
        }

        val temporary = File(directory, target.name + ".copying")
        try {
            appContext.contentResolver.openInputStream(Uri.parse(source))?.use { input ->
                temporary.outputStream().buffered().use { output -> input.copyTo(output, 1024 * 1024) }
            } ?: throw IOException("Android could not open the selected model document.")

            if (model.sizeBytes != null && temporary.length() != model.sizeBytes) {
                throw IOException("The copied model size does not match the source document.")
            }
            if (target.exists()) target.delete()
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            target.absolutePath
        } catch (error: Exception) {
            temporary.delete()
            throw error
        }
    }
}
