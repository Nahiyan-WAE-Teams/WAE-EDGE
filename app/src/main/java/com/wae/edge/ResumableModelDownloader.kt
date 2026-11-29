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
        expectedSizeBytes: Long? = null,
        headers: Map<String, String> = emptyMap(),
        onProgress: (Progress) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        require(url.startsWith("https://", ignoreCase = true)) { "Model downloads must use HTTPS." }
        require(fileName.matches(Regex("[A-Za-z0-9._-]{1,180}"))) { "Invalid model filename." }
        require(expectedSizeBytes == null || expectedSizeBytes > 0L) { "Expected model size must be positive." }
        stagingDirectory.mkdirs()
        val part = File(stagingDirectory, "${fileName}.part")
        val metadata = File(stagingDirectory, "${fileName}.download")
        val target = File(stagingDirectory, fileName)
        val saved = Properties().apply {
            if (metadata.isFile) metadata.inputStream().use { load(it) }
        }
        val savedExpectedSize = saved.getProperty("expectedSize")?.toLongOrNull()
        if ((saved.getProperty("url") != null && saved.getProperty("url") != url) ||
            (savedExpectedSize != null && expectedSizeBytes != null && savedExpectedSize != expectedSizeBytes)
        ) {
            part.delete()
            metadata.delete()
            saved.clear()
        }
        saved.setProperty("url", url)
        expectedSizeBytes?.let { saved.setProperty("expectedSize", it.toString()) }
        persist(metadata, saved)

        var lastError: IOException? = null
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            try {
                var offset = part.takeIf { it.exists() }?.length() ?: 0L
                val oldEtag = saved.getProperty("etag")
                val oldLastModified = saved.getProperty("lastModified")
                val validator = oldEtag?.takeIf { it.isNotBlank() } ?: oldLastModified?.takeIf { it.isNotBlank() }
                if (offset > 0L && validator == null) {
                    // Without a validator, a mutable "main" URL could serve a different object.
                    part.delete()
                    saved.remove("total")
                    offset = 0L
                }
                val connection = openDownloadConnection(url, offset, validator, headers)
                try {
                    val code = connection.responseCode
                    if (code == 416) {
                        val total = saved.getProperty("total")?.toLongOrNull()
                        if (total != null && offset == total &&
                            (expectedSizeBytes == null || total == expectedSizeBytes)
                        ) {
                            verifyAndPromote(part, target, metadata, expectedSha256, expectedSizeBytes)
                            return@withContext target
                        }
                        part.delete()
                        saved.remove("etag")
                        saved.remove("lastModified")
                        saved.remove("total")
                        persist(metadata, saved)
                        throw IOException("Server rejected resume offset; restarting transfer.")
                    }
                    if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                        throw IOException("Download server returned HTTP ${code}.")
                    }
                    val responseEtag = connection.getHeaderField("ETag")
                    val responseLastModified = connection.getHeaderField("Last-Modified")
                    if (offset > 0L && code == HttpURLConnection.HTTP_PARTIAL &&
                        ((!oldEtag.isNullOrBlank() && !responseEtag.isNullOrBlank() && oldEtag != responseEtag) ||
                            (!oldLastModified.isNullOrBlank() && !responseLastModified.isNullOrBlank() && oldLastModified != responseLastModified))
                    ) {
                        part.delete()
                        saved.remove("etag")
                        saved.remove("lastModified")
                        saved.remove("total")
                        persist(metadata, saved)
                        throw IOException("Remote model changed during resume; restarting from byte zero.")
                    }
                    val contentRange = connection.getHeaderField("Content-Range")
                    val parsedRange = if (code == HttpURLConnection.HTTP_PARTIAL) parseContentRange(contentRange) else null
                    if (code == HttpURLConnection.HTTP_PARTIAL && parsedRange == null) {
                        throw IOException("Server returned a malformed Content-Range; partial data was retained.")
                    }
                    if (code == HttpURLConnection.HTTP_PARTIAL && parsedRange!!.first != offset) {
                        throw IOException("Server returned an unexpected byte range; partial data was retained.")
                    }
                    if (code == HttpURLConnection.HTTP_PARTIAL && parsedRange!!.third == null) {
                        throw IOException("Server omitted the total object size; safe completion cannot be verified.")
                    }
                    val append = offset > 0L && code == HttpURLConnection.HTTP_PARTIAL
                    val responseLength = connection.getHeaderFieldLong("Content-Length", -1L)
                    if (code == HttpURLConnection.HTTP_PARTIAL && responseLength >= 0L &&
                        responseLength != parsedRange!!.second - parsedRange.first + 1L
                    ) {
                        throw IOException("Content-Length does not match Content-Range.")
                    }
                    if (offset > 0L && code == HttpURLConnection.HTTP_OK) {
                        // Range was ignored or If-Range detected a changed object. This is a full response.
                        part.delete()
                        saved.remove("etag")
                        saved.remove("lastModified")
                        saved.remove("total")
                    }
                    val startOffset = if (append) offset else 0L
                    val totalBytes = if (code == HttpURLConnection.HTTP_PARTIAL) {
                        parsedRange!!.third
                    } else responseLength.takeIf { it >= 0L }
                    if (expectedSizeBytes != null && totalBytes != null && totalBytes != expectedSizeBytes) {
                        throw IOException("Remote file size changed or does not match Hugging Face metadata.")
                    }
                    if (!responseEtag.isNullOrBlank()) saved.setProperty("etag", responseEtag)
                    if (!responseLastModified.isNullOrBlank()) saved.setProperty("lastModified", responseLastModified)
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
                    val expectedTotal = expectedSizeBytes ?: saved.getProperty("total")?.toLongOrNull()
                    if (expectedTotal != null && part.length() != expectedTotal) {
                        throw IOException("Transfer incomplete (${part.length()} of ${expectedTotal} bytes).")
                    }
                    onProgress(Progress(part.length(), expectedTotal, attempt, append))
                    verifyAndPromote(part, target, metadata, expectedSha256, expectedSizeBytes)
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

    private fun openDownloadConnection(
        address: String,
        offset: Long,
        validator: String?,
        headers: Map<String, String>
    ): HttpURLConnection {
        val origin = URL(address)
        var current = origin
        repeat(6) {
            if (!current.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Insecure download redirect blocked.")
            }
            val connection = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0L) {
                    setRequestProperty("Range", "bytes=${offset}-")
                    if (!validator.isNullOrBlank()) setRequestProperty("If-Range", validator)
                }
                // Never forward credentials to a CDN or unrelated redirect host.
                if (current.host.equals(origin.host, ignoreCase = true)) {
                    headers.forEach { (name, value) -> setRequestProperty(name, value) }
                }
            }
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("Download redirect omitted its Location header.")
                current = URL(current, location)
            } else {
                return connection
            }
        }
        throw IOException("Download server exceeded the redirect limit.")
    }

    private fun parseContentRange(value: String?): Triple<Long, Long, Long?>? {
        if (value.isNullOrBlank()) return null
        val match = Regex("^bytes (\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE).matchEntire(value.trim())
            ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
        if (end < start || (total != null && (total <= end || total <= 0L))) return null
        return Triple(start, end, total)
    }

    private fun persist(file: File, properties: Properties) {
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.outputStream().use { properties.store(it, "WAE edge resumable download") }
        if (!temporary.renameTo(file)) {
            temporary.copyTo(file, overwrite = true)
            temporary.delete()
        }
    }

    private fun verifyAndPromote(
        part: File,
        target: File,
        metadata: File,
        expectedSha256: String?,
        expectedSizeBytes: Long?
    ) {
        if (!part.isFile) throw IOException("Partial model file is missing.")
        if (expectedSizeBytes != null && part.length() != expectedSizeBytes) {
            throw IOException("Downloaded model size does not match repository metadata.")
        }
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
