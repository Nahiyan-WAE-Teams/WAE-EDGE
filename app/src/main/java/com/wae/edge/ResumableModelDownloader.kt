package com.wae.edge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Properties
import kotlin.coroutines.coroutineContext

/** Resumable HTTPS downloader. Partial files remain in app-private storage after interruption. */
class ResumableModelDownloader(
    private val stagingDirectory: File,
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 45_000,
    private val maxAttempts: Int = 5
) {
    data class Progress(
        val downloadedBytes: Long,
        val totalBytes: Long?,
        val attempt: Int,
        val resumed: Boolean
    ) {
        val fraction: Float?
            get() = totalBytes?.takeIf { it > 0L }?.let {
                (downloadedBytes.toFloat() / it).coerceIn(0f, 1f)
            }
    }

    suspend fun download(
        url: String,
        fileName: String,
        expectedSha256: String? = null,
        onProgress: (Progress) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        require(url.startsWith("https://", ignoreCase = true)) { "Model downloads must use HTTPS." }
        require(fileName.matches(Regex("[A-Za-z0-9._-]{1,180}"))) { "Invalid model filename." }
        stagingDirectory.mkdirs()
        val part = File(stagingDirectory, "${fileName}.part")
        val metadata = File(stagingDirectory, "${fileName}.download")
        val target = File(stagingDirectory, fileName)
        val saved = Properties().apply {
            if (metadata.isFile) metadata.inputStream().use { load(it) }
        }
        if (saved.getProperty("url") != null && saved.getProperty("url") != url) {
            part.delete()
            metadata.delete()
            saved.clear()
        }
        saved.setProperty("url", url)
        persist(metadata, saved)

        var lastError: IOException? = null
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            try {
                val offset = part.takeIf { it.exists() }?.length() ?: 0L
                val oldEtag = saved.getProperty("etag")
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0L) {
                        setRequestProperty("Range", "bytes=${offset}-")
                        if (!oldEtag.isNullOrBlank()) setRequestProperty("If-Range", oldEtag)
                    }
                }
                try {
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_REQUESTED_RANGE_NOT_SATISFIABLE) {
                        val total = saved.getProperty("total")?.toLongOrNull()
                        if (total != null && offset == total) {
                            verifyAndPromote(part, target, metadata, expectedSha256)
                            return@withContext target
                        }
                        part.delete()
                        saved.remove("etag")
                        saved.remove("total")
                        persist(metadata, saved)
                        throw IOException("Server rejected resume offset; restarting transfer.")
                    }
                    if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                        throw IOException("Download server returned HTTP $" + "{code}.")
                    }
                    val responseEtag = connection.getHeaderField("ETag")
                    val contentRange = connection.getHeaderField("Content-Range")
                    val append = offset > 0L && code == HttpURLConnection.HTTP_PARTIAL &&
                        contentRange?.startsWith("bytes ${offset}-", ignoreCase = true) == true
                    if (offset > 0L && code == HttpURLConnection.HTTP_PARTIAL && !append) {
                        throw IOException("Server returned an invalid Content-Range; partial data was retained.")
                    }
                    if (offset > 0L && code == HttpURLConnection.HTTP_OK) {
                        // Range was ignored or If-Range detected a changed object. This is a full response.
                        part.delete()
                        saved.remove("etag")
                        saved.remove("total")
                    }
                    val startOffset = if (append) offset else 0L
                    val responseLength = connection.getHeaderFieldLong("Content-Length", -1L)
                    val totalBytes = if (code == HttpURLConnection.HTTP_PARTIAL) {
                        contentRange?.substringAfterLast('/')?.toLongOrNull()
                    } else responseLength.takeIf { it >= 0L }
                    if (!responseEtag.isNullOrBlank()) saved.setProperty("etag", responseEtag)
                    if (totalBytes != null) saved.setProperty("total", totalBytes.toString())
                    persist(metadata, saved)

                    connection.inputStream.use { input ->
                        FileOutputStream(part, append).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var lastReported = startOffset
                            while (true) {
                                coroutineContext.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                if (part.length() - lastReported >= 512 * 1024) {
                                    onProgress(Progress(part.length(), totalBytes, attempt, append))
                                    lastReported = part.length()
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    val expectedTotal = saved.getProperty("total")?.toLongOrNull()
                    if (expectedTotal != null && part.length() != expectedTotal) {
                        throw IOException("Transfer incomplete (${part.length()} of ${expectedTotal} bytes).")
                    }
                    onProgress(Progress(part.length(), expectedTotal, attempt, append))
                    verifyAndPromote(part, target, metadata, expectedSha256)
                    return@withContext target
                } finally {
                    connection.disconnect()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                lastError = error
                if (attempt < maxAttempts) delay((1_000L shl (attempt - 1)).coerceAtMost(16_000L))
            }
        }
        throw IOException("Download paused after ${maxAttempts} attempts. Partial data was retained for resume.", lastError)
    }

    private fun persist(file: File, properties: Properties) {
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.outputStream().use { properties.store(it, "WAE edge resumable download") }
        if (!temporary.renameTo(file)) {
            temporary.copyTo(file, overwrite = true)
            temporary.delete()
        }
    }

    private fun verifyAndPromote(part: File, target: File, metadata: File, expectedSha256: String?) {
        if (!part.isFile) throw IOException("Partial model file is missing.")
        if (!expectedSha256.isNullOrBlank() && !sha256(part).equals(expectedSha256.trim(), ignoreCase = true)) {
            part.delete()
            metadata.delete()
            throw IOException("SHA-256 verification failed. The partial file was discarded.")
        }
        if (target.exists() && !target.delete()) throw IOException("Could not replace existing model file.")
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            if (!part.delete()) target.delete()
        }
        metadata.delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
